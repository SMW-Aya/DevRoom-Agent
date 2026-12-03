package dev.reviewroom;

import com.fasterxml.jackson.databind.JsonNode;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockServletContext;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.support.GenericWebApplicationContext;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class FirstReleaseAcceptanceTest {
    private static final String REQUIREMENT = "@产品 活动满员后开放候补，有人取消后如何递补？";
    private static final String SUPERSEDED = "@产品 请再梳理一次候补规则";
    private static final String CONSTRAINT = "首版只做站内确认";
    private static final String DECISION = "取消后按队列递补，候补人在有效期内主动确认；首版只做站内确认。";
    private static final String TODO = "测试确认与过期并发时只有一个操作成功。";
    private static final String QUESTION = "候补这版怎么做，还有什么没测？";

    @TempDir Path data;
    private MockMvc mvc;

    @Test
    void demoFromEmptyDatabaseThroughRestartAndProjectIsolation() throws Exception {
        assertThat(Files.exists(data.resolve("release.mv.db"))).isFalse();
        String project;
        String room;
        String records;
        String todo;
        JsonNode finalHistory;
        try (var app = start(35000)) {
            assertThat(read(mvc.perform(get("/api/settings")), 200).path("demo").asBoolean()).isTrue();
            assertThat(read(mvc.perform(get("/api/rooms")), 200)).isEmpty();
            project = createProject("活动报名");
            room = project + "/rooms/" + id(read(send(post(project + "/rooms"), Map.of("title", "候补机制")), 201));
            records = project + "/review-records";
            message(room, REQUIREMENT);
            var first = waitFor(room, "WAITING").path("messages");
            assertThat(first).extracting(node -> node.path("author").asText())
                    .containsExactly("USER", "PRODUCT", "BACKEND", "QA");
            assertThat(first.at("/1/body").asText()).contains("按队列递补");
            assertThat(first.at("/2/body").asText()).contains("@测试");
            assertThat(first.at("/3/replyToSeq").asLong()).isEqualTo(3);
            assertThat(first.at("/3/body").asText()).contains("同时更新", "只有一个操作成功");
            System.out.println("RELEASE 01: #1 USER, #2 PRODUCT queue, #3 BACKEND @测试, #4 QA replies to #3");

            message(room, SUPERSEDED);
            var previous = read(mvc.perform(get(room)), 200).path("room");
            assertThat(previous.path("status").asText()).isEqualTo("RUNNING");
            var stream = mvc.perform(get(room + "/events")).andExpect(status().isOk())
                    .andExpect(request().asyncStarted()).andReturn();
            long eventId = previous.path("revision").asLong();
            try {
                assertThat(stream.getResponse().getContentAsString()).contains("id:" + eventId);
            } finally {
                stream.getRequest().getAsyncContext().complete();
            }

            message(room, CONSTRAINT);
            var afterInterrupt = waitFor(room, "WAITING");
            finalHistory = afterInterrupt.path("messages");
            assertThat(afterInterrupt.at("/room/version").asLong()).isEqualTo(previous.path("version").asLong() + 1);
            assertThat(finalHistory).hasSize(9);
            assertThat(finalHistory.at("/4/body").asText()).isEqualTo(SUPERSEDED);
            assertThat(finalHistory.at("/5/body").asText()).isEqualTo(CONSTRAINT);
            for (int index = 6; index < 9; index++) {
                assertThat(finalHistory.get(index).path("body").asText()).contains(CONSTRAINT);
            }
            assertThat(finalHistory.at("/8/replyToSeq").asLong()).isEqualTo(8);
            var restored = mvc.perform(get(room + "/events").header("Last-Event-ID", eventId))
                    .andExpect(status().isOk()).andExpect(request().asyncStarted()).andReturn();
            try {
                var event = restored.getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8);
                assertThat(event).contains("id:" + afterInterrupt.at("/room/revision").asLong());
                assertThat(parse(event.split("data:", 2)[1]).path("messages")).isEqualTo(finalHistory);
            } finally {
                restored.getRequest().getAsyncContext().complete();
            }
            System.out.println("RELEASE 02: #5 superseded, #6 live constraint, #7–#9 adopt scope; SSE restores #1–#9");

            var generated = read(mvc.perform(post(room + "/drafts")), 201);
            String draftId = id(generated);
            String draft = room + "/drafts/" + draftId;
            assertThat(read(mvc.perform(get(records)), 200)).isEmpty();
            var items = (com.fasterxml.jackson.databind.node.ArrayNode) generated.path("items").deepCopy();
            var decision = (com.fasterxml.jackson.databind.node.ObjectNode) items.get(0);
            var acceptance = (com.fasterxml.jackson.databind.node.ObjectNode) items.get(2);
            assertThat(decision.path("text").asText()).contains("按队列递补", CONSTRAINT);
            assertThat(acceptance.path("text").asText()).isEqualTo(TODO);
            assertThat(decision.path("sources")).extracting(node -> node.path("seq").asLong())
                    .containsExactlyInAnyOrder(6L, 7L);
            assertThat(acceptance.at("/sources/0/seq").asLong()).isEqualTo(9);
            for (var item : items) {
                assertThat(item.path("sources")).isNotEmpty();
                for (var source : item.path("sources")) {
                    assertThat(source.path("roomId").asText()).isEqualTo(room.substring(room.lastIndexOf('/') + 1));
                    long seq = source.path("seq").asLong();
                    assertThat(read(mvc.perform(get(room + "/messages/" + seq)), 200))
                            .isEqualTo(finalHistory.get((int) seq - 1));
                }
            }
            decision.put("text", DECISION).put("selected", true);
            acceptance.put("selected", true);
            var edited = read(send(put(draft), Map.of("editVersion", 0, "items", items)), 200);
            var confirm = Map.of("editVersion", edited.path("editVersion").asLong());
            var confirmed = read(send(post(draft + "/confirm"), confirm), 200);
            assertThat(confirmed.path("status").asText()).isEqualTo("CONFIRMED");
            assertThat(confirmed.path("originalItems")).isEqualTo(generated.path("originalItems"));
            assertThat(read(send(post(draft + "/confirm"), confirm), 200)).isEqualTo(confirmed);
            var saved = read(mvc.perform(get(records)), 200);
            assertThat(saved).extracting(node -> node.path("status").asText()).containsExactly("ACTIVE", "PENDING", "OPEN");
            assertThat(saved.get(0).path("text").asText()).isEqualTo(DECISION);
            todo = id(saved.get(2));
            var db = app.getBean(JdbcTemplate.class);
            var counts = db.queryForList(
                    "SELECT kind FROM review_records WHERE draft_id=? ORDER BY item_index", String.class, draftId);
            assertThat(counts).containsExactly("DECISION", "QUESTION", "ACCEPTANCE");
            System.out.println("RELEASE 03: decision sources #6/#7, todo source #9; DB has 1 decision, 1 pending question, 1 todo");
        }
        try (var app = start(35000)) {
            assertThat(read(mvc.perform(get(room + "/messages")), 200)).isEqualTo(finalHistory);
            var first = askFresh(project);
            assertThat(first.at("/decisions/0/text").asText()).isEqualTo(DECISION);
            assertThat(first.at("/openTodos/0/text").asText()).isEqualTo(TODO);
            assertThat(first.path("completedTodos")).isEmpty();
            var source = first.at("/decisions/0/sources/0");
            assertThat(read(mvc.perform(get(source.path("href").asText())), 200).path("body").asText())
                    .isEqualTo(source.path("body").asText());
            assertThat(read(mvc.perform(post(records + "/" + todo + "/complete")), 200).path("status").asText())
                    .isEqualTo("DONE");
            var updated = askFresh(project);
            assertThat(updated.path("openTodos")).isEmpty();
            assertThat(updated.at("/completedTodos/0/recordId").asText()).isEqualTo(todo);
            assertThat(updated.at("/completedTodos/0/status").asText()).isEqualTo("DONE");
            System.out.println("RELEASE 04: application restarted, new conversations reflect OPEN then DONE and source resolves");

            String other = createProject("第二个项目");
            var isolated = askFresh(other);
            assertThat(isolated.path("decisions")).isEmpty();
            assertThat(isolated.path("pendingQuestions")).isEmpty();
            assertThat(isolated.path("openTodos")).isEmpty();
            assertThat(isolated.path("completedTodos")).isEmpty();
            assertThat(isolated.at("/gaps/0").asText()).contains("发起评审");
            assertThat(isolated.toString()).doesNotContain(DECISION, TODO, todo);
            mvc.perform(get(source.path("href").asText().replace(project + "/", other + "/")))
                    .andExpect(status().isNotFound());
            System.out.println("RELEASE 05: second project sees no records and receives 404 for source from first project");
        }
    }

    @Test
    void demoTimeoutIsVisibleAndRoomContinuesAfterRestart() throws Exception {
        String room;
        try (var app = start(100)) {
            String project = createProject("超时验收");
            room = project + "/rooms/" + id(read(send(post(project + "/rooms"), Map.of("title", "候补超时")), 201));
            message(room, REQUIREMENT);
            var failed = waitFor(room, "FAILED");
            assertThat(failed.at("/room/turnReason").asText()).isEqualTo("MODEL_TIMEOUT");
            assertThat(failed.path("messages")).extracting(node -> node.path("author").asText())
                    .containsExactly("USER", "SYSTEM");
        }
        try (var app = start(35000)) {
            message(room, "@测试 请验证候补确认与过期并发");
            var recovered = waitFor(room, "WAITING");
            assertThat(recovered.path("messages")).extracting(node -> node.path("author").asText())
                    .containsExactly("USER", "SYSTEM", "USER", "QA");
        }
        System.out.println("RELEASE 06: demo 100 ms timeout recorded FAILED/MODEL_TIMEOUT; restart and @测试 restore replies");
    }

    private GenericWebApplicationContext start(long timeout) {
        var app = (GenericWebApplicationContext) new SpringApplicationBuilder(ReviewRoomApplication.class)
                .web(WebApplicationType.SERVLET)
                .contextFactory(type -> new GenericWebApplicationContext(new MockServletContext()))
                .run("--spring.datasource.url=jdbc:h2:file:" + data.resolve("release"),
                        "--spring.datasource.username=sa", "--spring.datasource.password=",
                        "--review.model.key=", "--review.worker.enabled=true", "--review.model.timeout-ms=" + timeout);
        mvc = MockMvcBuilders.webAppContextSetup(app).build();
        return app;
    }

    private String createProject(String name) throws Exception {
        return "/api/projects/" + id(read(send(post("/api/projects"), Map.of("name", name)), 201));
    }

    private void message(String room, String body) throws Exception {
        read(send(post(room + "/messages"), Map.of("requestId", UUID.randomUUID(), "body", body)), 201);
    }

    private JsonNode askFresh(String project) throws Exception {
        String path = project + "/assistant/conversations";
        path += "/" + id(read(mvc.perform(post(path)), 201));
        assertThat(read(mvc.perform(get(path)), 200).path("turns")).isEmpty();
        return read(send(post(path + "/turns"), Map.of("requestId", UUID.randomUUID(), "question", QUESTION)), 200)
                .path("answer");
    }

    private JsonNode waitFor(String room, String expected) throws Exception {
        var deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(10);
        JsonNode view;
        do {
            view = read(mvc.perform(get(room)), 200);
            if (expected.equals(view.at("/room/status").asText())) return view;
            Thread.sleep(40);
        } while (System.nanoTime() < deadline);
        throw new AssertionError("Expected " + expected + ", last snapshot: " + view);
    }

    private static final com.fasterxml.jackson.databind.ObjectMapper JSON = new com.fasterxml.jackson.databind.ObjectMapper();

    private ResultActions send(MockHttpServletRequestBuilder request, Object body) throws Exception {
        return mvc.perform(request.contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                .content(JSON.writeValueAsBytes(body)));
    }

    private static JsonNode read(ResultActions result, int expected) throws Exception {
        return parse(result.andExpect(status().is(expected)).andReturn().getResponse()
                .getContentAsString(java.nio.charset.StandardCharsets.UTF_8));
    }

    private static JsonNode parse(String body) throws Exception {
        return JSON.readTree(body);
    }

    private static String id(JsonNode entity) {
        return entity.path("id").asText();
    }
}
