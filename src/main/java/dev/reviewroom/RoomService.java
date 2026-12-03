package dev.reviewroom;

import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Pattern;

import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

@Service
public class RoomService {
    enum Role {
        PRODUCT("产品", "明确用户目标、范围和可验收的业务规则"),
        BACKEND("后端", "回应已有提议，指出数据状态、并发和故障处理上的取舍"),
        QA("测试", "挑战未覆盖的边界并给出可执行的验收用例");

        final String label;
        final String instruction;

        Role(String label, String instruction) {
            this.label = label;
            this.instruction = instruction;
        }

        static Role read(String value) {
            if (value == null) return null;
            for (Role role : values()) {
                if (role.label.equals(value) || role.name().equalsIgnoreCase(value)) return role;
            }
            return null;
        }
    }

    static final String DEFAULT_PROJECT = "default";
    static final int MAX_USER_MESSAGE_LENGTH = 3000;

    record Project(String id, String name, String constraints) {}
    record Room(String id, String projectId, String title, long version, long revision, String status,
                String nextRole, int remaining, String decision, String turnReason) {}
    record Message(long seq, String author, String body, String sentAt, String requestId, Long replyToSeq,
                   String selectionReason, Long selectionSourceSeq) {}
    record Submission(Message message, boolean created) {}
    record Snapshot(Room room, List<Message> messages) {}
    record Turn(Room room, Role role, List<Message> history, String projectConstraints) {}
    record Reply(String body, Long replyToSeq, String nextRole, boolean stop) {}
    private record Route(Role role, String reason) {}

    private static final int ROUND_LIMIT = 4;
    private static final Pattern MENTION = Pattern.compile(
            "(?<![a-zA-Z0-9_])@(产品|后端|测试|product|backend|qa)(?![\\p{L}\\p{N}_])", Pattern.CASE_INSENSITIVE);
    private static final Pattern QA_TOPIC = Pattern.compile("测试|验收|用例|回归|复现");
    private static final Pattern BACKEND_TOPIC = Pattern.compile("接口|数据库|并发|事务|实现|重试");
    private static final RowMapper<Project> PROJECT = (rs, n) -> new Project(rs.getString("id"), rs.getString("name"), rs.getString("constraints_text"));
    private static final RowMapper<Room> ROOM = (rs, n) -> new Room(
            rs.getString("id"), rs.getString("project_id"), rs.getString("title"), rs.getLong("version"), rs.getLong("revision"),
            rs.getString("status"), rs.getString("next_role"), rs.getInt("remaining"), rs.getString("record_text"), rs.getString("turn_reason"));
    private static final RowMapper<Message> MESSAGE = (rs, n) -> new Message(
            rs.getLong("seq"), rs.getString("author"), rs.getString("body"),
            rs.getTimestamp("created_at").toInstant().toString(), rs.getString("request_id"),
            rs.getObject("reply_to_seq", Long.class), rs.getString("selection_reason"),
            rs.getObject("selection_source_seq", Long.class));

    private final JdbcTemplate db;

    public RoomService(JdbcTemplate db) {
        this.db = db;
    }

    public List<Project> listProjects() {
        return db.query("SELECT id, name, constraints_text FROM projects ORDER BY created_at DESC, id DESC", PROJECT);
    }

    public Project createProject(String name) {
        return createProject(name, null);
    }

    public Project createProject(String name, String constraints) {
        if (name == null || name.isBlank() || name.strip().length() > 100) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "请输入 1–100 字的项目名称");
        }
        if (constraints != null && constraints.length() > 3000) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "项目约束最多 3000 字");
        }
        var project = new Project(UUID.randomUUID().toString(), name.strip(), constraints == null ? null : constraints.strip());
        db.update("INSERT INTO projects (id, name, constraints_text) VALUES (?, ?, ?)",
                project.id(), project.name(), project.constraints());
        return project;
    }

    public List<Room> list(String projectId) {
        requireProject(projectId);
        return db.query("SELECT * FROM rooms WHERE project_id=? ORDER BY created_at DESC, id DESC", ROOM, projectId);
    }

    public Room create(String projectId, String title) {
        requireProject(projectId);
        if (title == null || title.isBlank() || title.strip().length() > 100) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "请输入 1–100 字的评审标题");
        }
        String id = UUID.randomUUID().toString();
        db.update("""
                INSERT INTO rooms (id, project_id, title, version, revision, status, remaining)
                VALUES (?, ?, ?, 0, 0, 'WAITING', 0)
                """, id, projectId, title.strip());
        return loadScoped(projectId, id, false);
    }

    @Transactional
    public Snapshot snapshot(String projectId, String id) {
        return snapshotIfChanged(projectId, id, -1);
    }

    @Transactional
    public Snapshot snapshotIfChanged(String projectId, String id, long knownRevision) {
        Room room = loadScoped(projectId, id, true);
        if (room.revision() == knownRevision) return null;
        return new Snapshot(room, db.query(
                "SELECT * FROM messages WHERE room_id=? ORDER BY seq", MESSAGE, id));
    }

    Optional<Message> scopedMessage(String projectId, String roomId, long seq) {
        return db.query("""
                SELECT m.* FROM messages m JOIN rooms r ON r.id=m.room_id
                WHERE r.project_id=? AND m.room_id=? AND m.seq=?
                """, MESSAGE, projectId, roomId, seq).stream().findFirst();
    }

    @Transactional
    public Submission submit(String projectId, String id, String body, UUID requestId, Long replyToSeq) {
        if (requestId == null) {
            throw problem(HttpStatus.BAD_REQUEST, "REQUEST_ID_REQUIRED", "请提供客户端生成的 UUID requestId");
        }
        Room room = loadScoped(projectId, id, true);
        List<Message> previous = db.query("SELECT * FROM messages WHERE room_id=? AND request_id=?",
                MESSAGE, id, requestId.toString());
        if (!previous.isEmpty()) {
            Message message = previous.getFirst();
            if (!Objects.equals(body, message.body()) || !Objects.equals(replyToSeq, message.replyToSeq())) {
                throw problem(HttpStatus.CONFLICT, "REQUEST_ID_CONFLICT", "该房间已使用此 requestId 发送不同正文或引用");
            }
            return new Submission(message, false);
        }
        if (body == null || body.isBlank() || body.length() > MAX_USER_MESSAGE_LENGTH) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "消息须在 1–3000 字之间");
        }
        if (!validReplyTarget(id, replyToSeq)) {
            throw problem(HttpStatus.BAD_REQUEST, "INVALID_REPLY_TO_SEQ", "replyToSeq 必须指向当前房间已存在的消息");
        }
        String topic = body;
        if (replyToSeq != null) {
            topic += "\n" + db.queryForObject("SELECT body FROM messages WHERE room_id=? AND seq=?",
                    String.class, id, replyToSeq);
        }
        Route route = initialRoute(body, topic);
        long seq = append(room, "USER", body, requestId.toString(), replyToSeq, null, null);
        db.update("""
                UPDATE rooms SET version=version+1, revision=revision+1,
                    status='RUNNING', next_role=?, remaining=?, turn_reason=? WHERE id=?
                """, route.role().name(), ROUND_LIMIT, route.reason(), id);
        return new Submission(db.queryForObject("SELECT * FROM messages WHERE room_id=? AND seq=?", MESSAGE, id, seq), true);
    }

    @Transactional
    public void pause(String projectId, String id) {
        Room room = loadScoped(projectId, id, true);
        if ("RUNNING".equals(room.status()) || "SUMMARIZING".equals(room.status())) {
            db.update("""
                    UPDATE rooms SET version=version+1, revision=revision+1, status='WAITING',
                        next_role=NULL, remaining=0, turn_reason='PAUSED' WHERE id=?
                    """, id);
        }
    }

    @Transactional
    public void summarize(String projectId, String id) {
        Room room = loadScoped(projectId, id, true);
        if (room.revision() == 0 || "SUMMARIZING".equals(room.status())) return;
        db.update("""
                UPDATE rooms SET version=version+1, revision=revision+1, status='SUMMARIZING',
                    next_role=NULL, remaining=0, turn_reason=NULL WHERE id=?
                """, id);
    }

    List<String> unfinished() {
        return db.queryForList("""
                SELECT id FROM rooms WHERE status IN ('RUNNING', 'SUMMARIZING') ORDER BY created_at
                """, String.class);
    }

    @Transactional
    public Turn next(String id) {
        Room room = loadForWorker(id);
        if (!"RUNNING".equals(room.status()) && !"SUMMARIZING".equals(room.status())) return null;
        List<Message> recent = db.query("""
                SELECT * FROM (
                    SELECT * FROM messages WHERE room_id=? ORDER BY seq DESC LIMIT 24
                ) AS recent ORDER BY seq
                """, MESSAGE, id);
        return new Turn(room, Role.read(room.nextRole()), recent, projectConstraints(room.projectId()));
    }

    List<Message> recentBusinessMessages(String roomId) {
        return db.query("""
                SELECT * FROM (
                    SELECT * FROM messages WHERE room_id=? AND author IN ('USER', 'PRODUCT', 'BACKEND', 'QA')
                    ORDER BY seq DESC LIMIT 24
                ) AS recent ORDER BY seq
                """, MESSAGE, roomId);
    }

    String projectConstraints(String projectId) {
        return db.queryForObject("SELECT constraints_text FROM projects WHERE id=?", String.class, projectId);
    }

    @Transactional
    public boolean finish(Turn turn, Reply reply) {
        Room current = loadForWorker(turn.room().id());
        if (!matches(current, turn)) return false;
        if (reply == null || reply.body() == null || reply.body().isBlank() || reply.body().length() > 5000
                || !validReplyTarget(current.id(), reply.replyToSeq())
                || (turn.role() == null && !"SUMMARIZING".equals(current.status()))) {
            failCurrent(current, "INVALID_MODEL_REPLY");
        } else if (turn.role() == null) {
            append(current, "RECORD", reply.body(), null, null, null, null);
            db.update("""
                    UPDATE rooms SET record_text=?, revision=revision+1, status='WAITING' WHERE id=?
                    """, reply.body(), current.id());
        } else {
            Message source = turn.history().getLast();
            String reason = current.turnReason() == null ? "RESUMED" : current.turnReason();
            append(current, turn.role().name(), reply.body(), null, reply.replyToSeq(), reason, source.seq());
            Route route = followUp(current, turn.role(), reply);
            Role next = route.role();
            db.update("""
                    UPDATE rooms SET status=?, next_role=?, remaining=?, turn_reason=?, revision=revision+1 WHERE id=?
                    """, next == null ? "WAITING" : "RUNNING", next == null ? null : next.name(),
                    next == null ? 0 : current.remaining() - 1, route.reason(), current.id());
        }
        return true;
    }

    @Transactional
    public void fail(Turn turn, String reason) {
        Room current = loadForWorker(turn.room().id());
        if (matches(current, turn)) failCurrent(current, reason);
    }

    private static boolean matches(Room current, Turn turn) {
        return current.version() == turn.room().version() && current.revision() == turn.room().revision();
    }

    private void failCurrent(Room room, String reason) {
        append(room, "SYSTEM", "本轮已停止（" + reason + "）。讨论记录已保存，可以重新点名继续。",
                null, null, null, null);
        db.update("""
                UPDATE rooms SET status='FAILED', next_role=NULL, remaining=0, turn_reason=?, revision=revision+1 WHERE id=?
                """, reason, room.id());
    }

    private boolean validReplyTarget(String roomId, Long seq) {
        return seq == null || (seq > 0 && Boolean.TRUE.equals(db.queryForObject(
                "SELECT EXISTS (SELECT 1 FROM messages WHERE room_id=? AND seq=?)", Boolean.class, roomId, seq)));
    }

    private static Route initialRoute(String body, String topic) {
        Role mentioned = mentioned(body, null);
        if (mentioned != null) return new Route(mentioned, "MENTION");
        if (QA_TOPIC.matcher(topic).find()) return new Route(Role.QA, "CONTEXT_QA");
        if (BACKEND_TOPIC.matcher(topic).find()) return new Route(Role.BACKEND, "CONTEXT_BACKEND");
        return new Route(Role.PRODUCT, "CONTEXT_PRODUCT");
    }

    private static Route followUp(Room room, Role speaker, Reply reply) {
        if (room.remaining() <= 1) return new Route(null, "ROUND_LIMIT");
        Role mentioned = mentioned(reply.body(), speaker);
        if (mentioned != null) return new Route(mentioned, "MENTION");
        if (reply.stop()) return new Route(null, "MODEL_STOP");
        Role candidate = Role.read(reply.nextRole());
        if (candidate == speaker) return new Route(null, "SELF_LOOP");
        if (candidate != null) return new Route(candidate, "MODEL_CANDIDATE");
        if (reply.nextRole() != null) return new Route(null, "UNKNOWN_ROLE");
        if (mentioned(reply.body(), null) == speaker) return new Route(null, "SELF_LOOP");
        return new Route(null, "NO_FOLLOW_UP");
    }

    private static Role mentioned(String body, Role speaker) {
        var match = MENTION.matcher(body);
        while (match.find()) {
            Role role = Role.read(match.group(1));
            if (role != speaker) return role;
        }
        return null;
    }

    void requireProject(String projectId) {
        if (!Boolean.TRUE.equals(db.queryForObject("SELECT EXISTS (SELECT 1 FROM projects WHERE id=?)",
                Boolean.class, projectId))) {
            throw problem(HttpStatus.NOT_FOUND, "PROJECT_NOT_FOUND", "项目不存在");
        }
    }

    Room loadScoped(String projectId, String id, boolean lock) {
        return roomOrThrow(db.query("SELECT * FROM rooms WHERE id=? AND project_id=?" + (lock ? " FOR UPDATE" : ""),
                ROOM, id, projectId));
    }

    private Room loadForWorker(String id) {
        return roomOrThrow(db.query("SELECT * FROM rooms WHERE id=? FOR UPDATE", ROOM, id));
    }

    private static Room roomOrThrow(List<Room> rooms) {
        return rooms.stream().findFirst()
                .orElseThrow(() -> problem(HttpStatus.NOT_FOUND, "ROOM_NOT_FOUND", "当前项目中不存在该房间"));
    }

    static ResponseStatusException problem(HttpStatus status, String code, String detail) {
        var exception = new ResponseStatusException(status, detail);
        exception.getBody().setProperty("code", code);
        return exception;
    }

    // All writers hold the same room row lock until the message and room revision commit together.
    private long append(Room room, String author, String body, String requestId, Long replyToSeq,
                        String selectionReason, Long selectionSourceSeq) {
        Long seq = db.queryForObject("SELECT COALESCE(MAX(seq), 0)+1 FROM messages WHERE room_id=?",
                Long.class, room.id());
        db.update("""
                INSERT INTO messages (room_id, seq, author, body, request_id, reply_to_seq,
                                      selection_reason, selection_source_seq)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                """, room.id(), seq, author, body, requestId, replyToSeq, selectionReason, selectionSourceSeq);
        return Objects.requireNonNull(seq);
    }
}
