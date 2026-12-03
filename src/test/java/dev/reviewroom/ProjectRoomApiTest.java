package dev.reviewroom;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.TestExecutionListeners;
import org.springframework.test.context.support.DependencyInjectionTestExecutionListener;
import org.springframework.test.context.web.ServletTestExecutionListener;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.ResultActions;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest(properties = {
        "review.worker.enabled=false",
        "review.model.key=",
        "spring.datasource.url=jdbc:h2:mem:project-room-api"
})
@AutoConfigureMockMvc
@TestExecutionListeners({ServletTestExecutionListener.class, DependencyInjectionTestExecutionListener.class})
class ProjectRoomApiTest {
    @Autowired private MockMvc mvc;
    @Autowired private ObjectMapper json;

    @Test
    void scopesRoomsAndReplyTargetsToTheirParents() throws Exception {
        String projectA = createProject("项目 A");
        String projectB = createProject("项目 B");
        String roomA = createRoom(projectA);
        String roomB = createRoom(projectB);
        mvc.perform(get("/api/projects")).andExpect(status().isOk())
                .andExpect(jsonPath("$[?(@.id == '%s')]", projectA.substring(projectA.lastIndexOf('/') + 1)).exists())
                .andExpect(jsonPath("$[?(@.id == '%s')]", projectB.substring(projectB.lastIndexOf('/') + 1)).exists());
        mvc.perform(get(projectA + "/rooms")).andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(1))
                .andExpect(jsonPath("$[0].id").value(roomA.substring(roomA.lastIndexOf('/') + 1)));
        mvc.perform(get("/api/projects/missing/rooms")).andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("PROJECT_NOT_FOUND"));

        UUID sharedId = UUID.randomUUID();
        submit(roomA, sharedId, "项目 A 的消息", null).andExpect(status().isCreated());
        submit(roomA, UUID.randomUUID(), "回复 A", 1L).andExpect(status().isCreated())
                .andExpect(jsonPath("$.replyToSeq").value(1));
        var fractionalReply = json.createObjectNode().put("requestId", UUID.randomUUID().toString())
                .put("body", "无效的小数引用").put("replyToSeq", 1.5);
        mvc.perform(post(roomA + "/messages").contentType(MediaType.APPLICATION_JSON).content(fractionalReply.toString()))
                .andExpect(status().isBadRequest());
        submit(roomB, sharedId, "项目 B 的消息", 2L).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_REPLY_TO_SEQ"));
        submit(roomB, sharedId, "项目 B 的消息", null).andExpect(status().isCreated())
                .andExpect(jsonPath("$.seq").value(1));

        String roomBPath = roomB.substring(projectB.length());
        String wrongScope = projectA + roomBPath;
        for (String route : List.of(wrongScope, wrongScope + "/messages", "/api" + roomBPath)) {
            mvc.perform(get(route)).andExpect(status().isNotFound())
                    .andExpect(jsonPath("$.code").value("ROOM_NOT_FOUND"));
        }
        mvc.perform(get(wrongScope + "/events").accept(MediaType.TEXT_EVENT_STREAM))
                .andExpect(status().isNotFound()).andExpect(jsonPath("$.code").value("ROOM_NOT_FOUND"));
        submit(wrongScope, UUID.randomUUID(), "越界引用", 1L).andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("ROOM_NOT_FOUND"));
    }

    @Test
    void concurrentRetriesReturnOneCommittedMessageAndThenSequenceNewMessages() throws Exception {
        String room = createRoom(createProject("并发重发"));
        UUID requestId = UUID.randomUUID();
        int concurrency = 12;
        var gate = new CyclicBarrier(concurrency);
        try (var workers = Executors.newFixedThreadPool(concurrency)) {
            List<Future<MvcResult>> responses = new ArrayList<>();
            for (int i = 0; i < concurrency; i++) {
                responses.add(workers.submit(() -> {
                    gate.await(5, TimeUnit.SECONDS);
                    return submit(room, requestId, "原始消息", null).andReturn();
                }));
            }
            List<Integer> statuses = new ArrayList<>();
            for (var future : responses) {
                var response = future.get(10, TimeUnit.SECONDS).getResponse();
                statuses.add(response.getStatus());
                assertThat(json.readTree(response.getContentAsString()).path("seq").asLong()).isEqualTo(1);
            }
            assertThat(statuses).containsOnly(200, 201);
            assertThat(statuses).filteredOn(status -> status == 201).hasSize(1);
        }
        submit(room, requestId, "原始消息", null).andExpect(status().isOk());
        submit(room, requestId, "换正文", null).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("REQUEST_ID_CONFLICT"));
        submit(room, requestId, "原始消息", 1L).andExpect(status().isConflict());
        mvc.perform(get(room + "/messages")).andExpect(jsonPath("$.length()").value(1));
        for (int seq = 2; seq <= 4; seq++) {
            submit(room, UUID.randomUUID(), "第 " + seq + " 条消息", null)
                    .andExpect(status().isCreated()).andExpect(jsonPath("$.seq").value(seq));
        }
        var history = mvc.perform(get(room + "/messages")).andExpect(status().isOk()).andReturn();
        assertThat(json.readTree(history.getResponse().getContentAsString()))
                .extracting(message -> message.path("seq").asLong()).containsExactly(1L, 2L, 3L, 4L);
    }

    @Test
    void streamPushesChangesAndReconnectReturnsCompleteSnapshot() throws Exception {
        String room = createRoom(createProject("SSE 重连"));
        var first = subscribe(room, "");
        try {
            assertThat(first.getResponse().getContentAsString()).contains("id:0", "\"status\":\"WAITING\"");
            submit(room, UUID.randomUUID(), "streamed", null).andExpect(status().isCreated());
            awaitEvent(first, "id:1", "streamed", "\"status\":\"RUNNING\"");
        } finally {
            first.getRequest().getAsyncContext().complete();
        }

        submit(room, UUID.randomUUID(), "while-offline", 1L).andExpect(status().isCreated());
        mvc.perform(post(room + "/pause")).andExpect(status().isNoContent());

        var restored = subscribe(room, "1");
        try {
            assertThat(restored.getResponse().getContentAsString())
                    .contains("id:3", "event:snapshot", "streamed", "while-offline", "\"status\":\"WAITING\"");
            JsonNode snapshot = json.readTree(restored.getResponse().getContentAsString().split("data:", 2)[1].strip());
            assertThat(snapshot.path("messages")).hasSize(2);
            assertThat(snapshot.path("messages").get(0).path("seq").asLong()).isEqualTo(1);
            assertThat(snapshot.path("messages").get(1).path("seq").asLong()).isEqualTo(2);
        } finally {
            restored.getRequest().getAsyncContext().complete();
        }
    }

    private String createProject(String name) throws Exception {
        var response = mvc.perform(post("/api/projects").contentType(MediaType.APPLICATION_JSON)
                        .content(json.createObjectNode().put("name", name).toString()))
                .andExpect(status().isCreated()).andReturn();
        return "/api/projects/" + id(response);
    }

    private String createRoom(String project) throws Exception {
        String path = project + "/rooms";
        var response = mvc.perform(post(path).contentType(MediaType.APPLICATION_JSON).content("{\"title\":\"评审室\"}"))
                .andExpect(status().isCreated()).andReturn();
        return path + "/" + id(response);
    }

    private String id(MvcResult response) throws Exception {
        return json.readTree(response.getResponse().getContentAsString()).path("id").asText();
    }

    private ResultActions submit(String room, UUID id, String body, Long replyToSeq)
            throws Exception {
        var request = json.createObjectNode().put("requestId", id.toString()).put("body", body).put("replyToSeq", replyToSeq);
        return mvc.perform(post(room + "/messages").contentType(MediaType.APPLICATION_JSON).content(request.toString()));
    }

    private MvcResult subscribe(String room, String lastEventId) throws Exception {
        return mvc.perform(get(room + "/events").accept(MediaType.TEXT_EVENT_STREAM).header("Last-Event-ID", lastEventId))
                .andExpect(status().isOk()).andExpect(content().contentTypeCompatibleWith(MediaType.TEXT_EVENT_STREAM))
                .andExpect(request().asyncStarted()).andReturn();
    }

    private static void awaitEvent(MvcResult stream, String... fragments) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        String content;
        do {
            content = stream.getResponse().getContentAsString();
            if (content.endsWith("\n\n") && content.contains(fragments[0])) break;
            Thread.sleep(25);
        } while (System.nanoTime() < deadline);
        assertThat(content).contains(fragments);
    }
}
