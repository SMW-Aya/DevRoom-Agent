package dev.reviewroom;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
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
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest(properties = {
        "review.worker.enabled=false",
        "review.model.key=",
        "spring.datasource.url=jdbc:h2:mem:assistant-api"
})
@AutoConfigureMockMvc
@TestExecutionListeners({ServletTestExecutionListener.class, DependencyInjectionTestExecutionListener.class})
class AssistantApiTest {
    private static final String QUESTION = "候补这版怎么做，还有什么没测？";
    private static final String TODO = "测试确认与过期并发";
    private static final String OLD = "只做站内确认";
    private static final String NEW = "站内确认，另加邮件提醒";
    private static final String ORIGINAL = "候补初版评审，讨论站内确认以及过期并发";
    private static final String PENDING = "提醒发送失败后如何重试？";

    @Autowired private MockMvc mvc;
    @Autowired private ObjectMapper json;
    @Autowired private JdbcTemplate db;

    @Test
    void freshConversationsUseCurrentProjectRecordsAndLinkToOriginalMessages() throws Exception {
        mvc.perform(get("/api/settings")).andExpect(status().isOk()).andExpect(jsonPath("$.demo").value(true));
        String a = project("项目 A", "只在候补场景评审");
        String room = room(a);
        send(room, ORIGINAL);
        confirm(room, 1, OLD, true);
        var records = read(get(a + "/review-records"));
        String oldId = id(records.get(0));
        String todoId = id(records.get(2));

        String first = newConversation(a);
        UUID requestId = UUID.randomUUID();
        var firstTurn = body(ask(first, QUESTION, requestId).andExpect(status().isOk())
                .andExpect(jsonPath("$.seq").value(1))
                .andExpect(jsonPath("$.answer.text").value(org.hamcrest.Matchers.containsString(OLD)))
                .andExpect(jsonPath("$.answer.decisions[0].text").value(OLD))
                .andExpect(jsonPath("$.answer.pendingQuestions[0].text").value(PENDING))
                .andExpect(jsonPath("$.answer.openTodos[0].text").value(TODO))
                .andExpect(jsonPath("$.answer.openTodos[0].status").value("OPEN"))
                .andExpect(jsonPath("$.answer.completedTodos").isEmpty()));
        var source = firstTurn.at("/answer/decisions/0/sources/0");
        assertThat(source.path("body").asText()).isEqualTo(ORIGINAL);
        assertThat(source.path("href").asText()).isEqualTo(room + "/messages/1");
        mvc.perform(get(source.path("href").asText())).andExpect(status().isOk())
                .andExpect(jsonPath("$.seq").value(1)).andExpect(jsonPath("$.body").value(ORIGINAL));

        mvc.perform(post(a + "/review-records/" + todoId + "/complete")).andExpect(status().isOk());
        assertThat(body(ask(first, QUESTION, requestId).andExpect(status().isOk()))).isEqualTo(firstTurn);
        ask(first, "修改后的问题", requestId).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("REQUEST_ID_CONFLICT"));
        mvc.perform(get(first)).andExpect(status().isOk()).andExpect(jsonPath("$.turns.length()").value(1));

        String afterCompletion = newConversation(a);
        ask(afterCompletion, "下一步做什么", UUID.randomUUID()).andExpect(status().isOk())
                .andExpect(jsonPath("$.answer.openTodos").isEmpty())
                .andExpect(jsonPath("$.answer.completedTodos[0].recordId").value(todoId))
                .andExpect(jsonPath("$.answer.completedTodos[0].status").value("DONE"));

        send(room, "新版群消息，增加邮件提醒");
        confirm(room, 2, NEW, false);
        records = read(get(a + "/review-records"));
        String replacementId = id(records.get(0));
        mvc.perform(withJson(post(a + "/review-records/" + oldId + "/supersede"),
                Map.of("replacementId", replacementId))).andExpect(status().isOk());
        String afterReplacement = newConversation(a);
        var updated = body(ask(afterReplacement, "本版确定了什么", UUID.randomUUID()).andExpect(status().isOk())
                .andExpect(jsonPath("$.answer.decisions.length()").value(1))
                .andExpect(jsonPath("$.answer.decisions[0].text").value(NEW))
                .andExpect(jsonPath("$.answer.decisions[0].sources[0].body").value("新版群消息，增加邮件提醒"))
                .andExpect(jsonPath("$.answer.completedTodos[0].recordId").value(todoId)));
        assertThat(updated.at("/answer/text").asText()).doesNotContain(OLD);
        mvc.perform(get(updated.at("/answer/decisions/0/sources/0/href").asText()))
                .andExpect(status().isOk()).andExpect(jsonPath("$.seq").value(2));
        mvc.perform(get(first)).andExpect(status().isOk())
                .andExpect(jsonPath("$.turns[0].answer.decisions[0].sources[0].body").value(ORIGINAL));

        String b = project("项目 B", "");
        String other = newConversation(b);
        var empty = body(ask(other, QUESTION, UUID.randomUUID()).andExpect(status().isOk())
                .andExpect(jsonPath("$.answer.decisions").isEmpty())
                .andExpect(jsonPath("$.answer.pendingQuestions").isEmpty())
                .andExpect(jsonPath("$.answer.openTodos").isEmpty())
                .andExpect(jsonPath("$.answer.completedTodos").isEmpty())
                .andExpect(jsonPath("$.answer.gaps[0]").value(org.hamcrest.Matchers.containsString("发起评审"))));
        assertThat(empty.toString()).doesNotContain(OLD, NEW, ORIGINAL, TODO, oldId, todoId);
        mvc.perform(get(b + "/assistant/conversations")).andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(1));
        mvc.perform(get(b + "/assistant/conversations/" + lastSegment(first))).andExpect(status().isNotFound());
        ask(b + "/assistant/conversations/" + lastSegment(first), QUESTION, UUID.randomUUID())
                .andExpect(status().isNotFound());
        mvc.perform(get(b + "/rooms/" + lastSegment(room) + "/messages/1")).andExpect(status().isNotFound());
    }

    @Test
    void opensDiscussionWithSavedGoalAndOnlySelectedVerifiedBackground() throws Exception {
        String a = project("开场项目", "不接入第三方短信");
        String room = room(a);
        send(room, ORIGINAL);
        confirm(room, 1, OLD, true);
        var records = read(get(a + "/review-records"));
        String todoId = id(records.get(2));
        mvc.perform(post(a + "/review-records/" + todoId + "/complete")).andExpect(status().isOk());
        String session = newConversation(a);
        open(session, List.of(todoId)).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("ASSISTANT_GOAL_REQUIRED"));
        mvc.perform(withJson(put(session + "/goal"), Map.of("goal", "复核候补取消规则"))).andExpect(status().isOk());

        String otherProject = project("其他项目", "");
        String otherRoom = room(otherProject);
        send(otherRoom, "不可跨项目引用的消息");
        confirm(otherRoom, 1, "不可携带的决定", false);
        String foreignId = id(read(get(otherProject + "/review-records")).get(0));
        open(session, List.of(foreignId)).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("REVIEW_BACKGROUND_UNAVAILABLE"));
        mvc.perform(get(a + "/rooms")).andExpect(status().isOk()).andExpect(jsonPath("$.length()").value(1));

        var opened = body(open(session, List.of(todoId)).andExpect(status().isCreated())
                .andExpect(jsonPath("$.room.status").value("RUNNING"))
                .andExpect(jsonPath("$.opening.seq").value(1))
                .andExpect(jsonPath("$.background.length()").value(1))
                .andExpect(jsonPath("$.background[0].status").value("DONE"))
                .andExpect(jsonPath("$.background[0].sources[0].href").value(room + "/messages/1")));
        String opening = opened.at("/opening/body").asText();
        assertThat(opening).contains("复核候补取消规则", "不接入第三方短信", "已完成待办｜" + TODO)
                .doesNotContain(OLD, PENDING, "不可携带的决定");
        mvc.perform(get(a + "/rooms/" + id(opened.path("room")) + "/messages/1"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.body").value(opening));

        String oldId = id(records.get(0));
        send(room, "新版决定来源");
        confirm(room, 2, NEW, false);
        String newId = id(read(get(a + "/review-records")).get(0));
        mvc.perform(withJson(post(a + "/review-records/" + oldId + "/supersede"), Map.of("replacementId", newId)))
                .andExpect(status().isOk());
        open(session, List.of(oldId)).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("REVIEW_BACKGROUND_UNAVAILABLE"));
        mvc.perform(get(a + "/rooms")).andExpect(status().isOk()).andExpect(jsonPath("$.length()").value(2));
    }

    @Test
    void revalidatesSourceRoomAndMessageBeforeAnswering() throws Exception {
        String a = project("来源验证项目", "");
        String room = room(a);
        send(room, ORIGINAL);
        confirm(room, 1, OLD, true);
        var records = read(get(a + "/review-records"));

        String b = room(project("来源隔离项目", ""));
        send(b, "来源隔离项目的原文");
        db.update("UPDATE review_records SET source_refs=? WHERE id=?",
                json.writeValueAsString(List.of(new ReviewService.Source(lastSegment(b), 1L))), id(records.get(0)));
        db.update("UPDATE review_records SET source_refs=? WHERE id=?",
                json.writeValueAsString(List.of(new ReviewService.Source(lastSegment(room), 99L))), id(records.get(2)));

        var response = body(ask(newConversation(a), QUESTION, UUID.randomUUID()).andExpect(status().isOk())
                .andExpect(jsonPath("$.answer.decisions").isEmpty())
                .andExpect(jsonPath("$.answer.openTodos").isEmpty())
                .andExpect(jsonPath("$.answer.pendingQuestions[0].text").value(PENDING))
                .andExpect(jsonPath("$.answer.gaps[1]").value(org.hamcrest.Matchers.containsString("无法验证"))));
        assertThat(response.toString()).doesNotContain(OLD, TODO, "来源隔离项目的原文", lastSegment(b));
    }

    private String project(String name, String constraints) throws Exception {
        return "/api/projects/" + id(body(mvc.perform(withJson(post("/api/projects"),
                Map.of("name", name, "constraints", constraints))).andExpect(status().isCreated())));
    }

    private String room(String project) throws Exception {
        return project + "/rooms/" + id(body(mvc.perform(withJson(post(project + "/rooms"),
                Map.of("title", "候补评审"))).andExpect(status().isCreated())));
    }

    private void send(String room, String text) throws Exception {
        mvc.perform(withJson(post(room + "/messages"), Map.of("body", text, "requestId", UUID.randomUUID())))
                .andExpect(status().isCreated());
    }

    private void confirm(String room, long seq, String decision, boolean addTodo) throws Exception {
        String drafts = room + "/drafts";
        String draft = drafts + "/" + id(body(mvc.perform(post(drafts)).andExpect(status().isCreated())));
        var sources = List.of(new ReviewService.Source(lastSegment(room), seq));
        var items = new ArrayList<ReviewService.Item>();
        items.add(new ReviewService.Item(ReviewService.Kind.DECISION, decision, sources, true));
        if (addTodo) {
            items.add(new ReviewService.Item(ReviewService.Kind.QUESTION, PENDING, sources, false));
            items.add(new ReviewService.Item(ReviewService.Kind.ACCEPTANCE, TODO, sources, true));
        }
        mvc.perform(withJson(put(draft), Map.of("editVersion", 0, "items", items))).andExpect(status().isOk());
        mvc.perform(withJson(post(draft + "/confirm"), Map.of("editVersion", 1))).andExpect(status().isOk());
    }

    private String newConversation(String project) throws Exception {
        String path = project + "/assistant/conversations";
        var created = body(mvc.perform(post(path)).andExpect(status().isCreated()));
        String session = path + "/" + id(created);
        mvc.perform(get(session)).andExpect(status().isOk()).andExpect(jsonPath("$.turns").isEmpty())
                .andExpect(jsonPath("$.conversation.goal").isEmpty());
        return session;
    }

    private ResultActions ask(String session, String question, UUID requestId) throws Exception {
        return mvc.perform(withJson(post(session + "/turns"), Map.of("question", question, "requestId", requestId)));
    }

    private ResultActions open(String session, List<String> recordIds) throws Exception {
        return mvc.perform(withJson(post(session + "/rooms"), Map.of("title", "从个人对话发起",
                "backgroundRecordIds", recordIds, "includeProjectConstraints", true)));
    }

    private JsonNode read(MockHttpServletRequestBuilder request) throws Exception {
        return body(mvc.perform(request).andExpect(status().isOk()));
    }

    private JsonNode body(ResultActions actions) throws Exception {
        return json.readTree(actions.andReturn().getResponse().getContentAsByteArray());
    }

    private MockHttpServletRequestBuilder withJson(MockHttpServletRequestBuilder request, Object value) throws Exception {
        return request.contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsBytes(value));
    }

    private static String id(JsonNode node) {
        return node.path("id").asText();
    }

    private static String lastSegment(String path) {
        return path.substring(path.lastIndexOf('/') + 1);
    }
}
