package dev.reviewroom;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestExecutionListeners;
import org.springframework.test.context.support.DependencyInjectionTestExecutionListener;
import org.springframework.test.context.web.ServletTestExecutionListener;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.transaction.support.TransactionTemplate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest(properties = {
        "review.worker.enabled=false",
        "review.model.key=",
        "spring.datasource.url=jdbc:h2:mem:review-api"
})
@AutoConfigureMockMvc
@TestExecutionListeners({ServletTestExecutionListener.class, DependencyInjectionTestExecutionListener.class})
class ReviewApiTest {
    @Autowired private MockMvc mvc;
    @Autowired private ObjectMapper json;
    @Autowired private RoomService rooms;
    @Autowired private JdbcTemplate db;
    @Autowired private TransactionTemplate transactions;

    private record Scope(String projectId, String roomId) {
        String project() { return "/api/projects/" + projectId; }
        String room() { return project() + "/rooms/" + roomId; }
        String drafts() { return room() + "/drafts"; }
        String records() { return project() + "/review-records"; }
    }

    @Test
    void savesOnlyChosenEditsAndRetainsOriginalsSourcesAndPendingQuestions() throws Exception {
        var scope = scope("候补记录");
        send(scope, "活动满员后开放候补");
        var generated = generate(scope);
        String draft = scope.drafts() + "/" + id(generated);
        assertThat(generated.path("status").asText()).isEqualTo("DRAFT");
        assertThat(generated.path("items")).hasSize(3);
        mvc.perform(get(scope.records())).andExpect(status().isOk()).andExpect(jsonPath("$.length()").value(0));

        var edits = editedItems(generated, "仅站内确认", true);
        edits.add(item("DECISION", "另一个未选方案", scope.roomId(), 1, false));
        edits.add(item("ACCEPTANCE", "暂不创建待办", scope.roomId(), 1, false));
        edit(draft, 0, edits).andExpect(status().isOk())
                .andExpect(jsonPath("$.editVersion").value(1));
        confirm(draft, 0).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("DRAFT_EDIT_CONFLICT"));

        mvc.perform(post(scope.room() + "/pause")).andExpect(status().isNoContent());
        var retryGate = new CyclicBarrier(2);
        try (var workers = Executors.newFixedThreadPool(2)) {
            var first = workers.submit(() -> {
                retryGate.await(5, TimeUnit.SECONDS);
                return body(confirm(draft, 1)
                        .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("CONFIRMED")));
            });
            var second = workers.submit(() -> {
                retryGate.await(5, TimeUnit.SECONDS);
                return body(confirm(draft, 1).andExpect(status().isOk()));
            });
            assertThat(first.get(10, TimeUnit.SECONDS)).isEqualTo(second.get(10, TimeUnit.SECONDS));
        }
        send(scope, "确认后新增业务消息");
        confirm(draft, 1).andExpect(status().isOk());
        edit(draft, 1, edits).andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("DRAFT_CONFIRMED"));

        var records = body(mvc.perform(get(scope.records())).andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(3))
                .andExpect(jsonPath("$[0].text").value("仅站内确认"))
                .andExpect(jsonPath("$[0].sources[0].roomId").value(scope.roomId()))
                .andExpect(jsonPath("$[0].sources[0].seq").value(1))
                .andExpect(jsonPath("$[1].status").value("PENDING"))
                .andExpect(jsonPath("$[2].status").value("OPEN")));
        String todo = scope.records() + "/" + id(records.get(2)) + "/complete";
        mvc.perform(post(todo)).andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("DONE"))
                .andExpect(jsonPath("$.draftId").value(id(generated)))
                .andExpect(jsonPath("$.sources[0].seq").value(1));
        mvc.perform(post(todo)).andExpect(status().isOk()).andExpect(jsonPath("$.status").value("DONE"));
        mvc.perform(get(scope.room() + "/messages")).andExpect(status().isOk())
                .andExpect(jsonPath("$[0].body").value("活动满员后开放候补"));
        var saved = body(mvc.perform(get(draft)).andExpect(status().isOk())
                .andExpect(jsonPath("$.items[0].text").value("仅站内确认")));
        assertThat(saved.path("originalItems")).isEqualTo(generated.path("originalItems"));
        mvc.perform(get(scope.drafts())).andExpect(status().isOk())
                .andExpect(jsonPath("$[0].status").value("CONFIRMED"));
    }

    @Test
    void rejectsForgedSourcesAndWrongProjectOrRoomEvenWithMatchingSeq() throws Exception {
        var a = scope("项目 A");
        var b = scope("项目 B");
        send(a, "本项目原文");
        send(b, "另一个项目的消息");
        String draftId = id(generate(a));
        String draft = a.drafts() + "/" + draftId;
        for (var source : List.of(new ReviewService.Source(a.roomId(), 999L), new ReviewService.Source(b.roomId(), 1L))) {
            var items = json.createArrayNode().add(item("DECISION", "伪造来源", source.roomId(), source.seq(), true));
            edit(draft, 0, items).andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value("INVALID_DRAFT_SOURCE"));
        }
        mvc.perform(get(draft)).andExpect(status().isOk())
                .andExpect(jsonPath("$.editVersion").value(0))
                .andExpect(jsonPath("$.items[0].selected").value(false));
        String wrongProject = b.project() + "/rooms/" + a.roomId() + "/drafts/" + draftId;
        confirm(wrongProject, 0).andExpect(status().isNotFound()).andExpect(jsonPath("$.code").value("ROOM_NOT_FOUND"));
        confirm(b.drafts() + "/" + draftId, 0).andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("DRAFT_NOT_FOUND"));
    }

    @Test
    void confirmationWaitingOnACommittedMessageRejectsStaleDraft() throws Exception {
        var scope = scope("确认与消息并发");
        send(scope, "初次讨论");
        var generated = generate(scope);
        String draft = scope.drafts() + "/" + id(generated);
        edit(draft, 0, editedItems(generated, "旧范围", false)).andExpect(status().isOk());

        try (var worker = Executors.newSingleThreadExecutor()) {
            var result = transactions.execute(transaction -> {
                send(scope, "确认前插入新版范围");
                var pending = worker.submit(() -> confirm(draft, 1).andReturn());
                try {
                    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                    while (System.nanoTime() < deadline && !pending.isDone()) {
                        if (db.queryForObject("""
                                SELECT COUNT(*) FROM INFORMATION_SCHEMA.SESSIONS WHERE BLOCKER_ID IS NOT NULL
                                """, Integer.class) > 0) return pending;
                        Thread.sleep(10);
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new AssertionError(e);
                }
                throw new AssertionError("Confirmation did not wait for the room row lock");
            });
            var response = result.get(5, TimeUnit.SECONDS).getResponse();
            assertThat(response.getStatus()).isEqualTo(409);
            assertThat(json.readTree(response.getContentAsByteArray()).path("code").asText()).isEqualTo("DRAFT_STALE");
        }
        mvc.perform(get(scope.records())).andExpect(status().isOk()).andExpect(jsonPath("$.length()").value(0));
        mvc.perform(get(draft)).andExpect(status().isOk()).andExpect(jsonPath("$.status").value("DRAFT"));
        var fresh = generate(scope);
        assertThat(fresh.path("transcriptVersion").asLong()).isEqualTo(2);
        var refreshedDraft = scope.drafts() + "/" + id(fresh);
        edit(refreshedDraft, 0, editedItems(fresh, "新版范围", false)).andExpect(status().isOk());
        confirm(refreshedDraft, 1).andExpect(status().isOk());
    }

    @Test
    void supersessionIsScopedAndPreservesHistoryAndReplacementLinks() throws Exception {
        var a = scope("决定历史");
        var b = scope("其他项目");
        send(a, "讨论初版");
        send(b, "其他讨论");
        String old = saveDecision(a, "旧决定");
        String foreign = saveDecision(b, "隔离决定");
        send(a, "讨论更新");
        String newer = saveDecision(a, "新决定");
        String endpoint = a.records() + "/" + old + "/supersede";
        postJson(endpoint, Map.of("replacementId", foreign)).andExpect(status().isNotFound());
        postJson(endpoint, Map.of("replacementId", old)).andExpect(status().isBadRequest());
        postJson(endpoint, Map.of("replacementId", newer)).andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("SUPERSEDED"))
                .andExpect(jsonPath("$.supersededBy").value(newer));
        postJson(endpoint, Map.of("replacementId", newer)).andExpect(status().isOk());
        mvc.perform(get(a.records())).andExpect(status().isOk())
                .andExpect(jsonPath("$[?(@.text == '旧决定')]").isEmpty())
                .andExpect(jsonPath("$[?(@.text == '新决定')].id").value(newer));
        mvc.perform(get(a.records()).param("includeSuperseded", "true")).andExpect(status().isOk())
                .andExpect(jsonPath("$[?(@.text == '旧决定')].supersededBy").value(newer))
                .andExpect(jsonPath("$[?(@.text == '旧决定')].sources[0].seq").value(1))
                .andExpect(jsonPath("$[?(@.text == '隔离决定')]").isEmpty());
    }

    @Test
    void agentMessagesAdvanceTranscriptButLegacySummaryDoesNot() throws Exception {
        var scope = scope("业务消息版本");
        mvc.perform(post(scope.drafts())).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("EMPTY_DISCUSSION"));
        send(scope, "讨论范围");
        var generated = generate(scope);
        assertThat(rooms.finish(rooms.next(scope.roomId()), new RoomService.Reply("产品回复", 1L, null, true))).isTrue();
        confirm(scope.drafts() + "/" + id(generated), 0).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("DRAFT_STALE"));
        var fresh = generate(scope);
        rooms.summarize(scope.projectId(), scope.roomId());
        assertThat(rooms.finish(rooms.next(scope.roomId()), new RoomService.Reply("旧式摘要", null, null, true))).isTrue();
        confirm(scope.drafts() + "/" + id(fresh), 0).andExpect(status().isOk());
    }

    private Scope scope(String name) {
        var project = rooms.createProject(name);
        return new Scope(project.id(), rooms.create(project.id(), "方案评审").id());
    }

    private void send(Scope scope, String text) {
        rooms.submit(scope.projectId(), scope.roomId(), text, UUID.randomUUID(), null);
    }

    private JsonNode generate(Scope scope) throws Exception {
        return body(mvc.perform(post(scope.drafts())).andExpect(status().isCreated()));
    }

    private String saveDecision(Scope scope, String text) throws Exception {
        var draft = generate(scope);
        String path = scope.drafts() + "/" + id(draft);
        edit(path, 0, editedItems(draft, text, false)).andExpect(status().isOk());
        confirm(path, 1).andExpect(status().isOk());
        var records = body(mvc.perform(get(scope.records())).andExpect(status().isOk()));
        for (var record : records) {
            if (text.equals(record.path("text").asText())) return id(record);
        }
        throw new AssertionError("Missing decision " + text);
    }

    private ArrayNode editedItems(JsonNode draft, String decision, boolean todo) {
        ArrayNode items = draft.path("items").deepCopy();
        ((ObjectNode) items.get(0)).put("text", decision).put("selected", true);
        ((ObjectNode) items.get(2)).put("selected", todo);
        return items;
    }

    private JsonNode item(String kind, String text, String roomId, long seq, boolean selected) {
        return json.valueToTree(new ReviewService.Item(ReviewService.Kind.valueOf(kind), text,
                List.of(new ReviewService.Source(roomId, seq)), selected));
    }

    private ResultActions edit(String draft, long version, ArrayNode items) throws Exception {
        return mvc.perform(put(draft).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsBytes(Map.of("editVersion", version, "items", items))));
    }

    private ResultActions confirm(String draft, long version) throws Exception {
        return postJson(draft + "/confirm", Map.of("editVersion", version));
    }

    private ResultActions postJson(String path, Object request) throws Exception {
        return mvc.perform(post(path).contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsBytes(request)));
    }

    private JsonNode body(ResultActions result) throws Exception {
        return json.readTree(result.andReturn().getResponse().getContentAsByteArray());
    }

    private static String id(JsonNode object) {
        return object.path("id").asText();
    }
}
