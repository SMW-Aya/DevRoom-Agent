package dev.reviewroom;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.UUID;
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

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(properties = {
        "review.model.key=",
        "spring.datasource.url=jdbc:h2:mem:startup-smoke",
        "spring.datasource.username=sa",
        "spring.datasource.password="
})
@AutoConfigureMockMvc
// This smoke test uses real beans and can run without Mockito's JVM agent.
@TestExecutionListeners({ServletTestExecutionListener.class, DependencyInjectionTestExecutionListener.class})
class StartupSmokeTest {
    @Autowired
    private MockMvc mvc;
    @Autowired
    private ObjectMapper json;

    @Test
    void startsInDemoModeAndReadsTheInitializedDatabase() throws Exception {
        mvc.perform(get("/api/settings"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.demo").value(true));
        mvc.perform(get("/api/rooms"))
                .andExpect(status().isOk())
                .andExpect(content().json("[]"));
    }

    @Test
    void servesTheWorkbenchAndItsAssetsFromSpring() throws Exception {
        var page = mvc.perform(get("/")).andExpect(status().isOk()).andReturn();
        assertThat(page.getResponse().getForwardedUrl()).isEqualTo("index.html");
        mvc.perform(get("/index.html"))
                .andExpect(status().isOk())
                .andExpect(content().contentTypeCompatibleWith(MediaType.TEXT_HTML))
                .andExpect(content().string(containsString("/workbench.js")));
        mvc.perform(get("/workbench.css"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString(".workspace")));
        mvc.perform(get("/workbench.js"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("new EventSource")));
    }

    @Test
    void demoSchedulerCommitsTheMentionChainThroughThePublicApi() throws Exception {
        var project = mvc.perform(post("/api/projects").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"活动报名\",\"constraints\":\"首版只做站内确认\"}"))
                .andExpect(status().isCreated()).andReturn();
        String path = "/api/projects/" + json.readTree(project.getResponse().getContentAsString()).path("id").asText()
                + "/rooms";
        var room = mvc.perform(post(path).contentType(MediaType.APPLICATION_JSON).content("{\"title\":\"活动候补\"}"))
                .andExpect(status().isCreated()).andReturn();
        path += "/" + json.readTree(room.getResponse().getContentAsString()).path("id").asText();

        var request = json.createObjectNode().put("requestId", UUID.randomUUID().toString())
                .put("body", "@后端 最后一个候补名额怎么分配？");
        mvc.perform(post(path + "/messages").contentType(MediaType.APPLICATION_JSON).content(request.toString()))
                .andExpect(status().isCreated()).andExpect(jsonPath("$.author").value("USER"));

        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (System.nanoTime() < deadline) {
            var result = mvc.perform(get(path)).andExpect(status().isOk()).andReturn();
            var view = json.readTree(result.getResponse().getContentAsString());
            if ("WAITING".equals(view.at("/room/status").asText())) {
                var messages = view.path("messages");
                assertThat(messages).extracting(message -> message.path("author").asText())
                        .containsExactly("USER", "BACKEND", "QA");
                assertThat(messages.at("/1/body").asText()).contains("首版只做站内确认", "@测试");
                assertThat(messages.at("/2/replyToSeq").asLong()).isEqualTo(2L);
                return;
            }
            assertThat(view.at("/room/status").asText()).isEqualTo("RUNNING");
            Thread.sleep(50);
        }
        throw new AssertionError("The demo scheduler did not finish the room");
    }
}
