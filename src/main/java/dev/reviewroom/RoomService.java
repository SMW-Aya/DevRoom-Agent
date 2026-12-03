package dev.reviewroom;

import java.util.List;
import java.util.Locale;
import java.util.Objects;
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

    record Room(String id, String title, long version, long revision, String status,
                String nextRole, int remaining, String decision) {}
    record Message(long seq, String author, String body, String sentAt) {}
    record Snapshot(Room room, List<Message> messages) {}
    record Turn(Room room, Role role, List<Message> history) {}
    record Reply(String body, Role nextRole) {}

    private static final int ROUND_LIMIT = 4;
    private static final Pattern MENTION = Pattern.compile(
            "(?<![a-zA-Z0-9_])@(产品|后端|测试|product\\b|backend\\b|qa\\b)", Pattern.CASE_INSENSITIVE);
    private static final RowMapper<Room> ROOM = (rs, n) -> new Room(
            rs.getString("id"), rs.getString("title"), rs.getLong("version"), rs.getLong("revision"),
            rs.getString("status"), rs.getString("next_role"), rs.getInt("remaining"), rs.getString("record_text"));
    private static final RowMapper<Message> MESSAGE = (rs, n) -> new Message(
            rs.getLong("seq"), rs.getString("author"), rs.getString("body"),
            rs.getTimestamp("created_at").toInstant().toString());

    private final JdbcTemplate db;

    public RoomService(JdbcTemplate db) {
        this.db = db;
    }

    public List<Room> list() {
        return db.query("SELECT * FROM rooms ORDER BY created_at DESC, id DESC", ROOM);
    }

    public Room create(String title) {
        if (title == null || title.isBlank() || title.strip().length() > 100) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "请输入 1–100 字的评审标题");
        }
        String id = UUID.randomUUID().toString();
        db.update("INSERT INTO rooms (id, title, version, revision, status, remaining) VALUES (?, ?, 0, 0, 'WAITING', 0)",
                id, title.strip());
        return load(id, false);
    }

    @Transactional
    public Snapshot snapshot(String id) {
        Room room = load(id, true);
        return new Snapshot(room, db.query(
                "SELECT * FROM messages WHERE room_id=? ORDER BY seq", MESSAGE, id));
    }

    @Transactional
    public void submit(String id, String body, UUID requestId) {
        if (body == null || body.isBlank() || body.strip().length() > 3000 || requestId == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "消息须在 1–3000 字之间");
        }
        Room room = load(id, true);
        Integer exists = db.queryForObject(
                "SELECT COUNT(*) FROM messages WHERE room_id=? AND request_id=?", Integer.class, id, requestId.toString());
        if (exists != null && exists > 0) return;
        Role next = mentioned(body);
        if (next == null) next = Role.PRODUCT;
        append(room, "USER", body.strip(), requestId.toString());
        db.update("""
                UPDATE rooms SET version=version+1, revision=revision+1,
                    status='RUNNING', next_role=?, remaining=? WHERE id=?
                """, next.name(), ROUND_LIMIT, id);
    }

    @Transactional
    public void pause(String id) {
        Room room = load(id, true);
        if ("RUNNING".equals(room.status()) || "SUMMARIZING".equals(room.status())) {
            db.update("""
                    UPDATE rooms SET version=version+1, revision=revision+1, status='WAITING',
                        next_role=NULL, remaining=0 WHERE id=?
                    """, id);
        }
    }

    @Transactional
    public void summarize(String id) {
        Room room = load(id, true);
        if (room.revision() == 0 || "SUMMARIZING".equals(room.status())) return;
        db.update("""
                UPDATE rooms SET version=version+1, revision=revision+1, status='SUMMARIZING',
                    next_role=NULL, remaining=0 WHERE id=?
                """, id);
    }

    List<String> unfinished() {
        return db.queryForList("""
                SELECT id FROM rooms WHERE status IN ('RUNNING', 'SUMMARIZING') ORDER BY created_at
                """, String.class);
    }

    @Transactional
    public Turn next(String id) {
        Room room = load(id, true);
        if (!"RUNNING".equals(room.status()) && !"SUMMARIZING".equals(room.status())) return null;
        List<Message> recent = db.query("""
                SELECT * FROM (
                    SELECT * FROM messages WHERE room_id=? ORDER BY seq DESC LIMIT 24
                ) AS recent ORDER BY seq
                """, MESSAGE, id);
        return new Turn(room, Role.read(room.nextRole()), recent);
    }

    @Transactional
    public boolean finish(Turn turn, Reply reply) {
        Room current = load(turn.room().id(), true);
        if (current.version() != turn.room().version() || current.revision() != turn.room().revision()) return false;
        if (turn.role() == null) {
            append(current, "RECORD", reply.body(), null);
            db.update("""
                    UPDATE rooms SET record_text=?, revision=revision+1, status='WAITING' WHERE id=?
                    """, reply.body(), current.id());
        } else {
            append(current, turn.role().name(), reply.body(), null);
            Role next = mentioned(reply.body());
            if (next == null) next = reply.nextRole();
            if (next == turn.role() || current.remaining() <= 1) next = null;
            db.update("""
                    UPDATE rooms SET status=?, next_role=?, remaining=remaining-1, revision=revision+1 WHERE id=?
                    """, next == null ? "WAITING" : "RUNNING", next == null ? null : next.name(), current.id());
        }
        return true;
    }

    @Transactional
    public void fail(Turn turn) {
        Room current = load(turn.room().id(), true);
        if (current.version() != turn.room().version() || current.revision() != turn.room().revision()) return;
        append(current, "SYSTEM", "本轮模型响应失败。讨论记录已保存，可以重新点名继续。", null);
        db.update("""
                UPDATE rooms SET status='FAILED', next_role=NULL, remaining=0, revision=revision+1 WHERE id=?
                """, current.id());
    }

    static Role mentioned(String body) {
        var match = MENTION.matcher(body);
        return match.find() ? Role.read(match.group(1).toLowerCase(Locale.ROOT)) : null;
    }

    private Room load(String id, boolean lock) {
        return db.query("SELECT * FROM rooms WHERE id=?" + (lock ? " FOR UPDATE" : ""), ROOM, id)
                .stream().findFirst().orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "评审室不存在"));
    }

    private void append(Room room, String author, String body, String requestId) {
        Long seq = db.queryForObject("SELECT COALESCE(MAX(seq), 0)+1 FROM messages WHERE room_id=?",
                Long.class, room.id());
        db.update("INSERT INTO messages (room_id, seq, author, body, request_id) VALUES (?, ?, ?, ?, ?)",
                room.id(), Objects.requireNonNull(seq), author, body, requestId);
    }
}
