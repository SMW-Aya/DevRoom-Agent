package dev.reviewroom;

import java.nio.file.Path;
import java.sql.DriverManager;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.datasource.init.ScriptUtils;

import static org.assertj.core.api.Assertions.assertThat;

class DatabaseRestartTest {
    @TempDir
    private Path dataDirectory;

    @Test
    void keepsRoomWhenFileDatabaseIsInitializedAgain() {
        RoomService.Room created;
        try (var app = start()) {
            created = app.getBean(RoomService.class).create(RoomService.DEFAULT_PROJECT, "模块 01 重启验证");
        }
        try (var app = start()) {
            assertThat(app.getBean(RoomService.class).list(RoomService.DEFAULT_PROJECT)).containsExactly(created);
        }
    }

    @Test
    void migratesLegacyRowsAndKeepsExistingMessagesAndNewProjectScopeAcrossRestarts() throws Exception {
        UUID requestId = UUID.randomUUID();
        try (var connection = DriverManager.getConnection(databaseUrl(), "sa", "")) {
            ScriptUtils.executeSqlScript(connection, new ClassPathResource("schema.sql"));
            try (var sql = connection.createStatement()) {
                sql.executeUpdate("DROP TABLE assistant_turns");
                sql.executeUpdate("DROP TABLE assistant_conversations");
                sql.executeUpdate("DROP TABLE projects");
                sql.executeUpdate("""
                        INSERT INTO rooms (id, title, version, revision, status, remaining)
                        VALUES ('legacy-room', '原房间', 1, 2, 'WAITING', 0)
                        """);
                sql.executeUpdate("""
                        INSERT INTO messages (room_id, seq, author, body)
                        VALUES ('legacy-room', 2, 'PRODUCT', '原回复')
                        """);
            }
            try (var insert = connection.prepareStatement("""
                    INSERT INTO messages (room_id, seq, author, body, request_id)
                    VALUES ('legacy-room', 1, 'USER', '原消息', ?)
                    """)) {
                insert.setString(1, requestId.toString());
                insert.executeUpdate();
            }
        }

        String projectId;
        String roomId;
        RoomService.Snapshot legacySnapshot;
        RoomService.Snapshot newSnapshot;
        try (var app = start()) {
            var rooms = app.getBean(RoomService.class);
            var legacy = rooms.snapshot("default", "legacy-room");
            assertThat(legacy.room().projectId()).isEqualTo("default");
            assertThat(legacy.messages()).extracting(RoomService.Message::body).containsExactly("原消息", "原回复");
            assertThat(rooms.submit("default", "legacy-room", "原消息", requestId, null).created()).isFalse();
            assertThat(rooms.submit("default", "legacy-room", "迁移后的消息", UUID.randomUUID(), 2L).message().seq())
                    .isEqualTo(3);
            projectId = rooms.createProject("新项目").id();
            roomId = rooms.create(projectId, "新房间").id();
            rooms.submit(projectId, roomId, "新项目的消息", UUID.randomUUID(), null);
            legacySnapshot = rooms.snapshot("default", "legacy-room");
            newSnapshot = rooms.snapshot(projectId, roomId);
        }
        try (var app = start()) {
            var rooms = app.getBean(RoomService.class);
            assertThat(rooms.listProjects()).extracting(RoomService.Project::id).containsExactlyInAnyOrder("default", projectId);
            assertThat(rooms.snapshot("default", "legacy-room")).isEqualTo(legacySnapshot);
            assertThat(rooms.snapshot(projectId, roomId)).isEqualTo(newSnapshot);
        }
    }

    @Test
    void keepsConfirmedRecordsAndAssistantHistoryAfterRestartInModelMode() {
        String projectId;
        String roomId;
        ReviewService.Draft confirmed;
        List<ReviewService.ReviewRecord> records;
        String conversationId;
        AssistantService.Turn originalTurn;
        try (var app = start()) {
            assertThat(app.getBean(DiscussionModel.class).demo()).isTrue();
            var rooms = app.getBean(RoomService.class);
            var reviews = app.getBean(ReviewService.class);
            projectId = rooms.createProject("候补项目").id();
            roomId = rooms.create(projectId, "候补讨论").id();
            rooms.submit(projectId, roomId, "活动需要候补", UUID.randomUUID(), null);
            var source = List.of(new ReviewService.Source(roomId, 1L));
            var original = new ReviewService.Item(ReviewService.Kind.DECISION, "候补确认方案", source, false);
            var draft = reviews.saveGenerated(reviews.capture(projectId, roomId), List.of(original));
            reviews.edit(projectId, roomId, draft.id(), 0L, List.of(
                    new ReviewService.Item(ReviewService.Kind.DECISION, "仅站内确认", source, true),
                    new ReviewService.Item(ReviewService.Kind.ACCEPTANCE, "检查确认重试", source, true)));
            confirmed = reviews.confirm(projectId, roomId, draft.id(), 1L);
            reviews.complete(projectId, reviews.records(projectId, false).getLast().id());
            records = reviews.records(projectId, false);
            assertThat(records.getLast().status()).isEqualTo(ReviewService.RecordStatus.DONE);
            var assistant = app.getBean(AssistantService.class);
            conversationId = assistant.create(projectId).id();
            originalTurn = assistant.ask(projectId, conversationId, "本版确定了什么", UUID.randomUUID());
        }
        try (var app = start("local-test-mode")) {
            assertThat(app.getBean(DiscussionModel.class).demo()).isFalse();
            var reviews = app.getBean(ReviewService.class);
            assertThat(reviews.draft(projectId, roomId, confirmed.id())).isEqualTo(confirmed);
            assertThat(reviews.confirm(projectId, roomId, confirmed.id(), 1L)).isEqualTo(confirmed);
            assertThat(reviews.records(projectId, false)).isEqualTo(records);
            var assistant = app.getBean(AssistantService.class);
            assertThat(assistant.transcript(projectId, conversationId).turns()).containsExactly(originalTurn);
            String fresh = assistant.create(projectId).id();
            assertThat(assistant.transcript(projectId, fresh).turns()).isEmpty();
            var answer = assistant.ask(projectId, fresh, originalTurn.question(), UUID.randomUUID()).answer();
            assertThat(answer).isEqualTo(originalTurn.answer());
            assertThat(answer.decisions().getFirst().sources().getFirst().body()).isEqualTo("活动需要候补");
            assertThat(answer.completedTodos().getFirst().text()).isEqualTo("检查确认重试");
        }
    }

    private String databaseUrl() {
        return "jdbc:h2:file:" + dataDirectory.resolve("review-room");
    }

    private ConfigurableApplicationContext start() {
        return start("");
    }

    private ConfigurableApplicationContext start(String modelKey) {
        return new SpringApplicationBuilder(ReviewRoomApplication.class)
                .web(WebApplicationType.NONE)
                .run("--spring.datasource.url=" + databaseUrl(),
                        "--spring.datasource.username=sa",
                        "--spring.datasource.password=",
                        "--review.worker.enabled=false",
                        "--review.model.key=" + modelKey);
    }
}
