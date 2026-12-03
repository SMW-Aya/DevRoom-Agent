package dev.reviewroom;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import static dev.reviewroom.RoomService.problem;

@Service
class AssistantService {
    record Conversation(String id, String projectId, String goal, Instant createdAt) {}
    record Transcript(Conversation conversation, List<Turn> turns) {}
    record Turn(long seq, UUID requestId, String question, Answer answer, Instant createdAt) {}
    record Answer(String text, List<Evidence> decisions, List<Evidence> pendingQuestions,
                  List<Evidence> openTodos, List<Evidence> completedTodos, List<String> gaps) {}
    record Evidence(String recordId, String text, ReviewService.RecordStatus status, Instant updatedAt,
                    List<Citation> sources) {}
    record Citation(String roomId, long seq, String author, String body, String href) {}
    record OpenedRoom(RoomService.Room room, RoomService.Message opening, List<Evidence> background) {}

    private static final int MAX_GOAL = 1000;
    private static final int MAX_BACKGROUND = 12;
    private static final Pattern NEXT_STEPS = Pattern.compile("下一步|待办|没测|未完成|要做|还要|进度");
    private static final Pattern DECISIONS = Pattern.compile("本版|这版|确定|决定|方案|范围");
    private static final Set<String> BUSINESS_AUTHORS = Set.of("USER", "PRODUCT", "BACKEND", "QA");
    private static final RowMapper<Conversation> CONVERSATION = (rs, row) -> new Conversation(
            rs.getString("id"), rs.getString("project_id"), rs.getString("goal"),
            rs.getTimestamp("created_at").toInstant());

    private final JdbcTemplate db;
    private final RoomService rooms;
    private final ReviewService reviews;
    private final ObjectMapper json;
    private final RowMapper<Turn> turnRow;

    AssistantService(JdbcTemplate db, RoomService rooms, ReviewService reviews, ObjectMapper json) {
        this.db = db;
        this.rooms = rooms;
        this.reviews = reviews;
        this.json = json;
        turnRow = (rs, row) -> new Turn(rs.getLong("seq"), UUID.fromString(rs.getString("request_id")),
                rs.getString("question_text"), decode(rs.getString("answer_json")),
                rs.getTimestamp("created_at").toInstant());
    }

    public Conversation create(String projectId) {
        rooms.requireProject(projectId);
        String id = UUID.randomUUID().toString();
        db.update("INSERT INTO assistant_conversations (id, project_id) VALUES (?, ?)", id, projectId);
        return conversation(projectId, id, false);
    }

    public List<Conversation> list(String projectId) {
        rooms.requireProject(projectId);
        return db.query("""
                SELECT * FROM assistant_conversations WHERE project_id=? ORDER BY created_at DESC, id DESC
                """, CONVERSATION, projectId);
    }

    @Transactional(readOnly = true)
    public Transcript transcript(String projectId, String id) {
        var conversation = conversation(projectId, id, false);
        return new Transcript(conversation, db.query("""
                SELECT * FROM assistant_turns WHERE conversation_id=? ORDER BY seq
                """, turnRow, id));
    }

    @Transactional
    public Conversation setGoal(String projectId, String id, String goal) {
        conversation(projectId, id, true);
        if (goal != null && goal.strip().length() > MAX_GOAL) {
            throw problem(HttpStatus.BAD_REQUEST, "INVALID_ASSISTANT_GOAL", "会话目标最多 1000 字");
        }
        db.update("UPDATE assistant_conversations SET goal=? WHERE id=?",
                goal == null || goal.isBlank() ? null : goal.strip(), id);
        return conversation(projectId, id, false);
    }

    @Transactional
    public Turn ask(String projectId, String id, String question, UUID requestId) {
        conversation(projectId, id, true);
        if (question == null || question.isBlank() || question.length() > RoomService.MAX_USER_MESSAGE_LENGTH) {
            throw problem(HttpStatus.BAD_REQUEST, "INVALID_ASSISTANT_QUESTION", "请输入 1–3000 字的问题");
        }
        if (requestId == null) {
            throw problem(HttpStatus.BAD_REQUEST, "REQUEST_ID_REQUIRED", "请提供客户端生成的 UUID requestId");
        }

        var previous = db.query("SELECT * FROM assistant_turns WHERE conversation_id=? AND request_id=?",
                turnRow, id, requestId.toString());
        if (!previous.isEmpty()) {
            var turn = previous.getFirst();
            if (!turn.question().equals(question)) {
                throw problem(HttpStatus.CONFLICT, "REQUEST_ID_CONFLICT", "该对话已使用此 requestId 提交不同问题");
            }
            return turn;
        }

        var records = reviews.records(projectId, false);
        var evidence = verifySources(projectId, records);
        var answer = answer(question, evidence, evidence.size() < records.size());
        long seq = db.queryForObject("SELECT COALESCE(MAX(seq), 0) FROM assistant_turns WHERE conversation_id=?",
                Long.class, id) + 1;
        db.update("""
                INSERT INTO assistant_turns (conversation_id, seq, request_id, question_text, answer_json)
                VALUES (?, ?, ?, ?, ?)
                """, id, seq, requestId.toString(), question, encode(answer));
        return db.queryForObject("SELECT * FROM assistant_turns WHERE conversation_id=? AND seq=?", turnRow, id, seq);
    }

    @Transactional
    public OpenedRoom openRoom(String projectId, String id, String title,
                               List<String> backgroundRecordIds, boolean includeProjectConstraints) {
        var session = conversation(projectId, id, true);
        if (session.goal() == null) {
            throw problem(HttpStatus.CONFLICT, "ASSISTANT_GOAL_REQUIRED", "请先设置本次评审目标");
        }
        var selectedIds = backgroundRecordIds == null ? List.<String>of() : backgroundRecordIds;
        if (selectedIds.size() > MAX_BACKGROUND || selectedIds.stream().anyMatch(value -> value == null || value.isBlank())
                || new HashSet<>(selectedIds).size() != selectedIds.size()) {
            throw problem(HttpStatus.BAD_REQUEST, "INVALID_REVIEW_BACKGROUND", "请选择最多 12 条不同的项目记录");
        }
        var records = selectedIds.isEmpty() ? List.<ReviewService.ReviewRecord>of() :
                reviews.records(projectId, false).stream()
                        .filter(record -> selectedIds.contains(record.id())).toList();
        var evidence = verifySources(projectId, records);
        if (evidence.size() != selectedIds.size()) {
            throw problem(HttpStatus.CONFLICT, "REVIEW_BACKGROUND_UNAVAILABLE", "所选背景已失效、缺少有效来源或不属于当前项目，请刷新后重选");
        }

        var opening = new StringBuilder("评审目标\n").append(session.goal());
        if (includeProjectConstraints) {
            String constraints = rooms.projectConstraints(projectId);
            if (constraints != null && !constraints.isBlank()) {
                opening.append("\n\n项目约束\n").append(constraints);
            }
        }
        if (!evidence.isEmpty()) {
            opening.append("\n\n所选项目背景");
            for (var entry : evidence) {
                String references = entry.sources().stream()
                        .map(source -> source.roomId() + "#" + source.seq()).collect(Collectors.joining("、"));
                opening.append("\n- ").append(statusLabel(entry.status())).append("｜").append(entry.text())
                        .append("（来源 ").append(references).append("）");
            }
        }
        if (opening.length() > RoomService.MAX_USER_MESSAGE_LENGTH) {
            throw problem(HttpStatus.BAD_REQUEST, "REVIEW_OPENING_TOO_LONG", "开场超过 3000 字，请缩短目标或减少背景条目");
        }

        var room = rooms.create(projectId, title);
        var message = rooms.submit(projectId, room.id(), opening.toString(), UUID.randomUUID(), null).message();
        return new OpenedRoom(rooms.loadScoped(projectId, room.id(), false), message, evidence);
    }

    private Conversation conversation(String projectId, String id, boolean lock) {
        String sql = "SELECT * FROM assistant_conversations WHERE project_id=? AND id=?";
        return db.query(lock ? sql + " FOR UPDATE" : sql, CONVERSATION, projectId, id).stream().findFirst()
                .orElseThrow(() -> problem(HttpStatus.NOT_FOUND, "ASSISTANT_CONVERSATION_NOT_FOUND", "当前项目中不存在该个人对话"));
    }

    private List<Evidence> verifySources(String projectId, List<ReviewService.ReviewRecord> records) {
        var resolved = new HashMap<ReviewService.Source, Optional<Citation>>();
        var evidence = new ArrayList<Evidence>();
        for (var record : records) {
            if (record.sources() == null || record.sources().isEmpty()) continue;
            var sources = record.sources().stream()
                    .map(ref -> resolved.computeIfAbsent(ref, source -> resolveSource(projectId, source)))
                    .flatMap(Optional::stream).toList();
            if (sources.size() == record.sources().size()) {
                evidence.add(new Evidence(record.id(), record.text(), record.status(), record.updatedAt(), sources));
            }
        }
        return evidence;
    }

    private Optional<Citation> resolveSource(String projectId, ReviewService.Source source) {
        if (source == null || source.roomId() == null || source.seq() == null) return Optional.empty();
        return rooms.scopedMessage(projectId, source.roomId(), source.seq())
                .filter(message -> BUSINESS_AUTHORS.contains(message.author()))
                .map(message -> new Citation(source.roomId(), message.seq(), message.author(), message.body(),
                        "/api/projects/" + projectId + "/rooms/" + source.roomId() + "/messages/" + message.seq()));
    }

    private static Answer answer(String question, List<Evidence> evidence, boolean missingSources) {
        var decisions = withStatus(evidence, ReviewService.RecordStatus.ACTIVE);
        var pending = withStatus(evidence, ReviewService.RecordStatus.PENDING);
        var open = withStatus(evidence, ReviewService.RecordStatus.OPEN);
        var completed = withStatus(evidence, ReviewService.RecordStatus.DONE);
        var gaps = new ArrayList<String>();
        if (decisions.isEmpty()) gaps.add("当前项目缺少有可查来源的已确认方案或范围决定。可为这个问题发起评审并确认结论。");
        if (missingSources) gaps.add("有项目记录的原始消息无法验证，请回到评审记录核对来源。");

        String decisionText = section("本版已确认决定", decisions, "暂无可引用的有效决定。");
        String next = section("下一步待办", open, "暂无可引用的未完成待办。");
        boolean nextFirst = NEXT_STEPS.matcher(question).find() && !DECISIONS.matcher(question).find();
        String text = "以下是当前项目的评审记录。\n\n"
                + (nextFirst ? next + "\n\n" + decisionText : decisionText + "\n\n" + next)
                + "\n\n" + section("待定问题", pending, "暂无可引用的待定问题。")
                + "\n\n" + section("已完成待办", completed, "暂无可引用的已完成待办。");
        if (!gaps.isEmpty()) text += "\n\n" + String.join("\n", gaps);
        return new Answer(text, decisions, pending, open, completed, gaps);
    }

    private static List<Evidence> withStatus(List<Evidence> evidence, ReviewService.RecordStatus status) {
        return evidence.stream().filter(entry -> entry.status() == status).toList();
    }

    private static String section(String title, List<Evidence> entries, String empty) {
        return title + "\n" + (entries.isEmpty() ? empty :
                entries.stream().map(entry -> "- " + entry.text()).collect(Collectors.joining("\n")));
    }

    private static String statusLabel(ReviewService.RecordStatus status) {
        return switch (status) {
            case ACTIVE -> "已确认决定";
            case PENDING -> "待定问题";
            case OPEN -> "未完成待办";
            case DONE -> "已完成待办";
            case SUPERSEDED -> throw new IllegalStateException("Superseded record cannot be selected");
        };
    }

    private String encode(Answer answer) {
        try {
            return json.writeValueAsString(answer);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Unable to encode assistant answer", e);
        }
    }

    private Answer decode(String answer) {
        try {
            return json.readValue(answer, Answer.class);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Unable to decode saved assistant answer", e);
        }
    }
}
