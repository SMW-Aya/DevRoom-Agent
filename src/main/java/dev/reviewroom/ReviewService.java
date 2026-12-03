package dev.reviewroom;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import static dev.reviewroom.RoomService.problem;

@Service
class ReviewService {
    static final int MAX_ITEMS = 24;
    static final int MAX_TEXT_LENGTH = 400;
    static final int MAX_SOURCES = 8;

    enum Kind { DECISION, QUESTION, ACCEPTANCE }
    enum RecordStatus { ACTIVE, PENDING, OPEN, DONE, SUPERSEDED }

    record Source(String roomId, Long seq) {}
    record Item(Kind kind, String text, List<Source> sources, boolean selected) {}
    record Draft(String id, String roomId, long transcriptVersion, long editVersion, List<Item> originalItems,
                 List<Item> items, Instant createdAt, Instant confirmedAt) {
        public String getStatus() {
            return confirmedAt == null ? "DRAFT" : "CONFIRMED";
        }
    }
    record ReviewRecord(String id, String draftId, int itemIndex, Kind kind, String text, List<Source> sources,
                        RecordStatus status, String supersededBy, Instant confirmedAt, Instant updatedAt) {}

    private static final TypeReference<List<Item>> ITEMS = new TypeReference<>() {};
    private static final TypeReference<List<Source>> SOURCES = new TypeReference<>() {};
    private static final String RECORDS = """
            SELECT r.*, d.confirmed_at FROM review_records r
            JOIN review_drafts d ON r.draft_id=d.id JOIN rooms ON d.room_id=rooms.id
            WHERE rooms.project_id=? AND d.confirmed_at IS NOT NULL
            """;

    private final JdbcTemplate db;
    private final RoomService rooms;
    private final RowMapper<Draft> draftRow;
    private final RowMapper<ReviewRecord> recordRow;
    private final ObjectMapper json;

    ReviewService(JdbcTemplate db, RoomService rooms, ObjectMapper json) {
        this.db = db;
        this.rooms = rooms;
        this.json = json;
        draftRow = (rs, n) -> {
            var confirmed = rs.getTimestamp("confirmed_at");
            return new Draft(rs.getString("id"), rs.getString("room_id"), rs.getLong("transcript_version"),
                    rs.getLong("edit_version"), decode(rs.getString("original_items"), ITEMS),
                    decode(rs.getString("edited_items"), ITEMS), rs.getTimestamp("created_at").toInstant(),
                    confirmed == null ? null : confirmed.toInstant());
        };
        recordRow = (rs, n) -> new ReviewRecord(rs.getString("id"), rs.getString("draft_id"),
                rs.getInt("item_index"), Kind.valueOf(rs.getString("kind")), rs.getString("item_text"),
                decode(rs.getString("source_refs"), SOURCES), RecordStatus.valueOf(rs.getString("status")),
                rs.getString("superseded_by"), rs.getTimestamp("confirmed_at").toInstant(),
                rs.getTimestamp("updated_at").toInstant());
    }

    @Transactional
    public RoomService.Turn capture(String projectId, String roomId) {
        var room = rooms.loadScoped(projectId, roomId, true);
        var messages = rooms.recentBusinessMessages(roomId);
        if (messages.isEmpty()) {
            throw problem(HttpStatus.CONFLICT, "EMPTY_DISCUSSION", "请先在房间内发言，再生成草稿");
        }
        return new RoomService.Turn(room, null, messages, rooms.projectConstraints(projectId));
    }

    @Transactional
    public Draft saveGenerated(RoomService.Turn snapshot, List<Item> items) {
        var room = snapshot.room();
        rooms.loadScoped(room.projectId(), room.id(), true);
        var sourceSeqs = snapshot.history().stream().map(RoomService.Message::seq).collect(Collectors.toSet());
        validateItems(room.id(), items, sourceSeqs);
        long transcriptVersion = snapshot.history().getLast().seq();
        String id = UUID.randomUUID().toString();
        String payload = encode(items);
        db.update("""
                INSERT INTO review_drafts (id, room_id, transcript_version, edit_version, original_items, edited_items)
                VALUES (?, ?, ?, 0, ?, ?)
                """, id, room.id(), transcriptVersion, payload, payload);
        return findDraft(room.id(), id);
    }

    @Transactional(readOnly = true)
    public List<Draft> drafts(String projectId, String roomId) {
        rooms.loadScoped(projectId, roomId, false);
        return db.query("""
                SELECT * FROM review_drafts WHERE room_id=? ORDER BY created_at DESC, id DESC
                """, draftRow, roomId);
    }

    @Transactional(readOnly = true)
    public Draft draft(String projectId, String roomId, String draftId) {
        rooms.loadScoped(projectId, roomId, false);
        return findDraft(roomId, draftId);
    }

    @Transactional
    public Draft edit(String projectId, String roomId, String draftId, Long expectedVersion, List<Item> items) {
        rooms.loadScoped(projectId, roomId, true);
        var draft = findDraft(roomId, draftId);
        if (draft.confirmedAt() != null) {
            throw problem(HttpStatus.CONFLICT, "DRAFT_CONFIRMED", "草稿已确认");
        }
        checkEditVersion(draft, expectedVersion);
        validateAgainstTranscript(draft, items);
        if (draft.items().equals(items)) return draft;
        db.update("UPDATE review_drafts SET edited_items=?, edit_version=edit_version+1 WHERE id=?",
                encode(items), draftId);
        return findDraft(roomId, draftId);
    }

    @Transactional
    public Draft confirm(String projectId, String roomId, String draftId, Long expectedVersion) {
        // Every discussion writer locks this same row before appending a message.
        rooms.loadScoped(projectId, roomId, true);
        var draft = findDraft(roomId, draftId);
        checkEditVersion(draft, expectedVersion);
        if (draft.confirmedAt() != null) return draft;

        long currentVersion = db.queryForObject("""
                SELECT COALESCE(MAX(seq), 0) FROM messages WHERE room_id=?
                AND author IN ('USER', 'PRODUCT', 'BACKEND', 'QA')
                """, Long.class, roomId);
        if (currentVersion != draft.transcriptVersion()) {
            throw problem(HttpStatus.CONFLICT, "DRAFT_STALE", "讨论已有新消息，请重新生成并复核新版草稿");
        }

        validateAgainstTranscript(draft, draft.items());
        db.update("UPDATE review_drafts SET confirmed_at=CURRENT_TIMESTAMP WHERE id=?", draftId);
        for (int index = 0; index < draft.items().size(); index++) {
            var item = draft.items().get(index);
            if (!item.selected() && item.kind() != Kind.QUESTION) continue;
            var status = switch (item.kind()) {
                case DECISION -> RecordStatus.ACTIVE;
                case QUESTION -> RecordStatus.PENDING;
                case ACCEPTANCE -> RecordStatus.OPEN;
            };
            db.update("""
                    INSERT INTO review_records (id, draft_id, item_index, kind, item_text, source_refs, status)
                    VALUES (?, ?, ?, ?, ?, ?, ?)
                    """, UUID.randomUUID().toString(), draftId, index, item.kind().name(), item.text(),
                    encode(item.sources()), status.name());
        }
        return findDraft(roomId, draftId);
    }

    @Transactional(readOnly = true)
    public List<ReviewRecord> records(String projectId, boolean includeSuperseded) {
        rooms.requireProject(projectId);
        String filter = includeSuperseded ? "" : " AND r.status <> 'SUPERSEDED'";
        return db.query(RECORDS + filter + " ORDER BY d.confirmed_at DESC, d.id DESC, r.item_index",
                recordRow, projectId);
    }

    @Transactional
    public ReviewRecord complete(String projectId, String recordId) {
        lockProject(projectId);
        var record = findRecord(projectId, recordId);
        if (record.kind() != Kind.ACCEPTANCE) {
            throw problem(HttpStatus.CONFLICT, "NOT_A_TODO", "只有验收待办可以标为完成");
        }
        if (record.status() == RecordStatus.DONE) return record;
        db.update("UPDATE review_records SET status='DONE', updated_at=CURRENT_TIMESTAMP WHERE id=?", recordId);
        return findRecord(projectId, recordId);
    }

    @Transactional
    public ReviewRecord supersede(String projectId, String recordId, String replacementId) {
        if (replacementId == null || replacementId.isBlank() || recordId.equals(replacementId)) {
            throw problem(HttpStatus.BAD_REQUEST, "INVALID_REPLACEMENT", "请指定另一条已确认决定作为替代");
        }
        lockProject(projectId);
        var old = findRecord(projectId, recordId);
        var replacement = findRecord(projectId, replacementId);
        if (old.kind() == Kind.DECISION && replacementId.equals(old.supersededBy())) return old;
        if (old.status() != RecordStatus.ACTIVE || replacement.status() != RecordStatus.ACTIVE
                || replacement.confirmedAt().isBefore(old.confirmedAt()) || old.draftId().equals(replacement.draftId())) {
            throw problem(HttpStatus.CONFLICT, "INVALID_REPLACEMENT", "请选择同项目中后来确认且当前有效的决定");
        }

        db.update("""
                UPDATE review_records SET status='SUPERSEDED', superseded_by=?, updated_at=CURRENT_TIMESTAMP WHERE id=?
                """, replacementId, recordId);
        return findRecord(projectId, recordId);
    }

    private void lockProject(String projectId) {
        if (db.queryForList("SELECT id FROM projects WHERE id=? FOR UPDATE", String.class, projectId).isEmpty()) {
            throw problem(HttpStatus.NOT_FOUND, "PROJECT_NOT_FOUND", "项目不存在");
        }
    }

    private Draft findDraft(String roomId, String draftId) {
        return db.query("SELECT * FROM review_drafts WHERE room_id=? AND id=?", draftRow, roomId, draftId)
                .stream().findFirst().orElseThrow(() ->
                        problem(HttpStatus.NOT_FOUND, "DRAFT_NOT_FOUND", "当前房间中不存在该草稿"));
    }

    private ReviewRecord findRecord(String projectId, String id) {
        return db.query(RECORDS + " AND r.id=?", recordRow, projectId, id)
                .stream().findFirst().orElseThrow(() ->
                        problem(HttpStatus.NOT_FOUND, "REVIEW_RECORD_NOT_FOUND", "当前项目中不存在该记录"));
    }

    private static void checkEditVersion(Draft draft, Long expected) {
        if (expected == null || expected < 0) {
            throw problem(HttpStatus.BAD_REQUEST, "EDIT_VERSION_REQUIRED", "请提供读取到的草稿 editVersion");
        }
        if (expected != draft.editVersion()) {
            throw problem(HttpStatus.CONFLICT, "DRAFT_EDIT_CONFLICT", "草稿已修改，请刷新并复核最新内容");
        }
    }

    private void validateAgainstTranscript(Draft draft, List<Item> items) {
        var seqs = db.queryForList("""
                SELECT seq FROM messages WHERE room_id=? AND seq<=?
                AND author IN ('USER', 'PRODUCT', 'BACKEND', 'QA')
                """, Long.class, draft.roomId(), draft.transcriptVersion());
        validateItems(draft.roomId(), items, new HashSet<>(seqs));
    }

    private static void validateItems(String roomId, List<Item> items, Set<Long> allowedSeqs) {
        if (items == null || items.isEmpty() || items.size() > MAX_ITEMS) {
            throw problem(HttpStatus.BAD_REQUEST, "INVALID_DRAFT_ITEMS", "草稿须有 1–24 个条目");
        }
        for (var item : items) {
            if (item == null || item.kind() == null || item.text() == null || item.text().isBlank()
                    || item.text().length() > MAX_TEXT_LENGTH || (item.kind() == Kind.QUESTION && item.selected())) {
                throw problem(HttpStatus.BAD_REQUEST, "INVALID_DRAFT_ITEMS", "检查条目分类、选择状态和 400 字正文限制");
            }
            var sources = item.sources();
            if (sources == null || sources.isEmpty() || sources.size() > MAX_SOURCES
                    || sources.stream().anyMatch(source -> source == null || !roomId.equals(source.roomId())
                            || source.seq() == null || !allowedSeqs.contains(source.seq()))
                    || sources.stream().distinct().count() != sources.size()) {
                throw problem(HttpStatus.BAD_REQUEST, "INVALID_DRAFT_SOURCE", "每个条目须引用 1–8 条不同的当前房间快照消息");
            }
        }
    }

    private String encode(Object data) {
        try {
            return json.writeValueAsString(data);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Unable to encode review data", e);
        }
    }

    private <T> T decode(String data, TypeReference<T> type) {
        try {
            return json.readValue(data, type);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Unable to decode saved review data", e);
        }
    }
}
