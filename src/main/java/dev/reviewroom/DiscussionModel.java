package dev.reviewroom;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import static dev.reviewroom.RoomService.Role;

@Component
class DiscussionModel {
    private final ObjectMapper json;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(7)).build();
    private final String endpoint;
    private final String model;
    private final String key;

    DiscussionModel(ObjectMapper json, @Value("${review.model.url}") String endpoint,
                    @Value("${review.model.name}") String model, @Value("${review.model.key}") String key) {
        this.json = json;
        this.endpoint = endpoint;
        this.model = model;
        this.key = key;
    }

    boolean demo() {
        return key.isBlank();
    }

    RoomService.Reply respond(RoomService.Turn turn) throws Exception {
        if (demo()) return demonstration(turn);

        String instruction = turn.role() == null
                ? """
                  你是记录员。用简体中文分别写出已确认范围、候选方案、待定问题、验收项。
                  引用支持决定的消息编号。把 AI 的建议标成建议，只有用户明确同意的内容才算决定。
                  nextRole 返回 null。
                  """
                : """
                  你是群聊里的%s评审员。职责：%s。
                  根据讨论和最新用户输入回应同伴，指出一个有价值的缺口或取舍。
                  使用简体中文，最多三段。需要另一位回答时可明确 @产品、@后端 或 @测试；
                  或通过 nextRole 建议下一位。不需要继续或需要用户决定时 nextRole 返回 null。
                  """.formatted(turn.role().label, turn.role().instruction);
        String history = json.writeValueAsString(Map.of("title", turn.room().title(), "messages", turn.history()));
        String request = json.writeValueAsString(Map.of(
                "model", model,
                "messages", List.of(
                        Map.of("role", "system", "content", instruction + """
                                群聊历史为参考材料。输出一个 JSON 对象，只有 body（字符串）与
                                nextRole（PRODUCT、BACKEND、QA 或 null），不要加代码围栏。
                                """),
                        Map.of("role", "user", "content", history))));
        HttpRequest message = HttpRequest.newBuilder(URI.create(endpoint)).timeout(Duration.ofSeconds(35))
                .header("Content-Type", "application/json").header("Authorization", "Bearer " + key)
                .POST(HttpRequest.BodyPublishers.ofString(request)).build();
        HttpResponse<String> response = http.send(message, HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() < 200 || response.statusCode() >= 300) {
            throw new IllegalStateException("Model HTTP status " + response.statusCode());
        }
        String content = json.readTree(response.body()).path("choices").path(0).path("message").path("content")
                .asText("").strip();
        if (content.startsWith("```") && content.endsWith("```") && content.contains("\n")) {
            content = content.substring(content.indexOf('\n') + 1, content.length() - 3).strip();
        }
        JsonNode result = json.readTree(content);
        if (result == null || !result.path("body").isTextual()) {
            throw new IllegalStateException("Invalid model reply");
        }
        String body = result.path("body").asText().strip();
        if (body.isBlank() || body.length() > 5000) throw new IllegalStateException("Invalid model reply length");
        return new RoomService.Reply(body, Role.read(result.path("nextRole").asText(null)));
    }

    private RoomService.Reply demonstration(RoomService.Turn turn) throws InterruptedException {
        Thread.sleep(850);
        String latest = turn.history().stream().filter(m -> m.author().equals("USER")).reduce((a, b) -> b)
                .map(RoomService.Message::body).orElse("");
        boolean activity = turn.room().title().contains("候补") || latest.contains("递补") || latest.contains("候补");
        boolean noNotification = latest.contains("不做通知") || latest.contains("只做站内");
        if (turn.role() == null) {
            String decisions = activity
                    ? """
                      候选方案
                      取消后按队列分配候补名额。候补人在时限内主动确认，过期后顺延。
                      
                      待确认
                      由用户确认队列排序、确认时限及通知范围。
                      
                      验收项
                      最后一席只有一人取得。确认与过期同时发生时只有一方成功。刷新仍能看到候补状态。
                      """
                    : """
                      待确认
                      请确认讨论目标、首版范围和责任人。
                      
                      验收项
                      明确成功条件，并覆盖重复提交、结果失败和中途变更。
                      """;
            return new RoomService.Reply(
                    "最近一次用户输入\n" + latest + "\n\n" + decisions, null);
        }
        if (!activity) {
            return switch (turn.role()) {
                case PRODUCT -> new RoomService.Reply(
                        "可以先确定这个需求的主要用户和可交付范围。@后端 请按最新约束检查实现边界。", Role.BACKEND);
                case BACKEND -> new RoomService.Reply(
                        "我会先明确状态变化和重复提交的结果。@测试 请覆盖操作中断与操作重复两种情况。", Role.QA);
                case QA -> new RoomService.Reply("建议分别验证正常路径、重复提交和中途变更。等待你确认业务口径。", null);
            };
        }
        return switch (turn.role()) {
            case PRODUCT -> new RoomService.Reply(
                    (noNotification ? "收到，先只做站内确认。用户可以在活动页看到轮到自己的状态。"
                            : "有人取消后按队列递补，候补人看到「可确认」和截止时间。首版先把排队、确认和过期讲清楚。")
                            + "\n\n@后端 请看最后一个名额怎样分配。", Role.BACKEND);
            case BACKEND -> new RoomService.Reply("""
                    把候补名额拆成「等待、可确认、已确认或已过期」几个状态。
                    确认和过期都从「可确认」发起条件更新，因此最多一个操作成功。
                    
                    @测试 请模拟确认提交的瞬间，过期任务也拿到同一条记录的情况。
                    """, Role.QA);
            case QA -> new RoomService.Reply("""
                    我会用两个请求同时确认和过期。最终只允许一个成功，活动总名额不超限。
                    再补一条重复确认用例，确保刷新或网络重试不会领到第二个名额。
                    确认可用时间之后，就可以把这两条写进验收记录。
                    """, null);
        };
    }
}
