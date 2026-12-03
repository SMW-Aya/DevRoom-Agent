package dev.reviewroom;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import java.io.ByteArrayOutputStream;
import java.net.InetSocketAddress;
import java.net.SocketException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Flow;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.TestExecutionListeners;
import org.springframework.test.context.support.DependencyInjectionTestExecutionListener;

import static dev.reviewroom.RoomService.Reply;
import static dev.reviewroom.RoomService.Role;
import static dev.reviewroom.RoomService.Turn;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeFalse;

@SpringBootTest(properties = {
        "review.worker.enabled=false",
        "review.model.key=",
        "spring.datasource.url=jdbc:h2:mem:discussion"
})
@TestExecutionListeners(DependencyInjectionTestExecutionListener.class)
class DiscussionTest {
    @Autowired private RoomService rooms;
    @Autowired private DiscussionModel demo;
    @Autowired private ObjectMapper json;

    @Test
    void demoRoutesExplicitMentionsAndLinksTheBackendQuestion() {
        var room = newRoom("活动候补");
        send(room, "@后端 最后一个候补名额怎么分配？");
        var calls = new ModelCalls(5000);
        var worker = new DiscussionWorker(rooms, demo, calls);
        try {
            worker.execute(rooms.next(room.id()));
            worker.execute(rooms.next(room.id()));

            var view = view(room);
            assertThat(view.messages()).extracting(RoomService.Message::author).containsExactly("USER", "BACKEND", "QA");
            var backend = view.messages().get(1);
            assertThat(backend.body()).contains("@测试", "过期任务");
            assertThat(backend.selectionReason()).isEqualTo("MENTION");
            assertThat(backend.selectionSourceSeq()).isEqualTo(1L);
            var qa = view.messages().getLast();
            assertThat(qa.replyToSeq()).isEqualTo(backend.seq());
            assertThat(qa.selectionSourceSeq()).isEqualTo(backend.seq());
            assertThat(qa.selectionReason()).isEqualTo("MENTION");
            assertThat(qa.body()).contains("过期任务", "只有一个操作成功");
            assertThat(view.room().turnReason()).isEqualTo("MODEL_STOP");
            assertThat(rooms.next(room.id())).isNull();

            var ordinary = newRoom("首版范围");
            send(ordinary, "首版应该做什么？");
            worker.execute(rooms.next(ordinary.id()));
            assertThat(view(ordinary).messages().getLast().author()).isEqualTo("PRODUCT");
            assertThat(view(ordinary).room().status()).isEqualTo("WAITING");
            send(ordinary, "数据库并发如何处理？");
            assertThat(rooms.next(ordinary.id()).role()).isEqualTo(Role.BACKEND);
        } finally {
            worker.stop();
            calls.stop();
        }
    }

    @Test
    void newMessageAndPauseInvalidateInFlightResultsAndRetries() throws Exception {
        var room = newRoom("活动候补");
        var started = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var model = fake(turn -> {
            String latest = turn.history().getLast().body();
            if (latest.contains("最初")) {
                started.countDown();
                if (!release.await(5, TimeUnit.SECONDS)) throw new AssertionError("Old call was never released");
                return stop("旧回合回复");
            }
            return stop("采用新条件：" + latest);
        });
        var calls = new ModelCalls(6000);
        var worker = new DiscussionWorker(rooms, model, calls);
        send(room, "@后端 最初考虑短信");
        try (var executor = Executors.newSingleThreadExecutor()) {
            var oldTurn = rooms.next(room.id());
            var old = executor.submit(() -> worker.execute(oldTurn));
            try {
                assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
                send(room, "首版只做站内确认");
            } finally {
                release.countDown();
            }
            old.get(5, TimeUnit.SECONDS);
            assertThat(view(room).messages()).extracting(RoomService.Message::author).containsExactly("USER", "USER");

            var fresh = rooms.next(room.id());
            worker.execute(fresh);
            assertThat(rooms.finish(fresh, stop("重复完成"))).isFalse();
            assertThat(view(room).messages()).extracting(RoomService.Message::body)
                    .containsExactly("@后端 最初考虑短信", "首版只做站内确认", "采用新条件：首版只做站内确认");
            send(room, "@测试 再确认");
            var paused = rooms.next(room.id());
            rooms.pause(room.projectId(), room.id());
            assertThat(rooms.finish(paused, stop("暂停后迟到"))).isFalse();
            assertThat(view(room).room().turnReason()).isEqualTo("PAUSED");
            assertThat(view(room).messages()).hasSize(4);
        } finally {
            worker.stop();
            calls.stop();
        }
    }

    @Test
    void timeoutCanStopEvenWhenModelIgnoresInterrupt() throws Exception {
        var room = newRoom("超时");
        var release = new Semaphore(0);
        var returned = new CountDownLatch(1);
        var calls = new ModelCalls(500);
        var worker = new DiscussionWorker(rooms, fake(turn -> {
            if (turn.role() == Role.BACKEND) {
                release.acquireUninterruptibly();
                returned.countDown();
                return stop("超时迟到回复");
            }
            return stop("恢复讨论");
        }), calls);
        try {
            send(room, "@后端 等待");
            worker.execute(rooms.next(room.id()));
            assertThat(view(room).room().status()).isEqualTo("FAILED");
            assertThat(view(room).room().turnReason()).isEqualTo("MODEL_TIMEOUT");
            assertThat(view(room).messages()).extracting(RoomService.Message::author).containsExactly("USER", "SYSTEM");
            release.release();
            assertThat(returned.await(5, TimeUnit.SECONDS)).isTrue();
            send(room, "@测试 恢复");
            worker.execute(rooms.next(room.id()));
            assertThat(view(room).messages()).extracting(RoomService.Message::author)
                    .containsExactly("USER", "SYSTEM", "USER", "QA");
        } finally {
            release.release();
            worker.stop();
            calls.stop();
        }
    }

    @Test
    void validatesTargetsAndBoundsRoutingWithDeterministicReasons() {
        var room = newRoom("回合边界");
        send(room, "@未知角色 讨论方案");
        assertThat(rooms.next(room.id()).role()).isEqualTo(Role.PRODUCT);
        rooms.finish(rooms.next(room.id()), new Reply("不存在的引用", 999L, null, true));
        assertThat(view(room).room().turnReason()).isEqualTo("INVALID_MODEL_REPLY");

        send(room, "@后端 继续");
        rooms.finish(rooms.next(room.id()), new Reply("@后端 请自己接话", null, "BACKEND", false));
        assertThat(view(room).room().turnReason()).isEqualTo("SELF_LOOP");
        send(room, "@产品 继续");
        rooms.finish(rooms.next(room.id()), new Reply("建议未知角色接话", null, "DESIGN", false));
        assertThat(view(room).room().turnReason()).isEqualTo("UNKNOWN_ROLE");

        send(room, "@后端 继续");
        rooms.finish(rooms.next(room.id()), new Reply("@后端 @测试 请回答", null, "PRODUCT", true));
        assertThat(rooms.next(room.id()).role()).isEqualTo(Role.QA);
        rooms.finish(rooms.next(room.id()), new Reply("建议后端接话", null, "BACKEND", false));
        assertThat(rooms.next(room.id()).room().turnReason()).isEqualTo("MODEL_CANDIDATE");
        rooms.finish(rooms.next(room.id()), new Reply("@测试 再复核一次", null, null, false));
        rooms.finish(rooms.next(room.id()), new Reply("@产品 请补充", null, null, false));
        assertThat(view(room).room().turnReason()).isEqualTo("ROUND_LIMIT");
        assertThat(view(room).room().remaining()).isZero();
        assertThat(rooms.next(room.id())).isNull();
        assertThat(view(room).messages()).extracting(RoomService.Message::author)
                .endsWith("USER", "BACKEND", "QA", "BACKEND", "QA");
    }

    @ParameterizedTest(name = "HTTP loopback: {0}")
    @ValueSource(booleans = {false, true})
    void realAdapterUsesScopedContextAndParsesAPseudoProviderResponse(boolean loopback) throws Exception {
        var other = rooms.createProject("另一个项目", "另一项目约束");
        send(rooms.create(other.id(), "另一个房间"), "另一项目消息");
        var project = rooms.createProject("当前项目", "仅允许站内确认");
        var room = rooms.create(project.id(), "候补协议验证");
        send(room, "活动候补背景");
        send(room, "@后端 铜牌活动如何确认？");
        var request = new AtomicReference<String>();
        var authorization = new AtomicReference<String>();
        var modelReply = new AtomicReference<>("""
                {"body":"请校验重复确认","replyToSeq":2,"nextRole":"QA","stop":false}
                """);
        HttpServer server = loopback ? bindPseudoProvider() : null;
        DiscussionModel adapter;
        if (server != null) {
            server.createContext("/v1/chat/completions", exchange -> {
                try (exchange) {
                    authorization.set(exchange.getRequestHeaders().getFirst("Authorization"));
                    request.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
                    byte[] response = providerBody(modelReply.get()).getBytes(StandardCharsets.UTF_8);
                    exchange.sendResponseHeaders(200, response.length);
                    exchange.getResponseBody().write(response);
                }
            });
            server.start();
            adapter = new DiscussionModel(json, "http://127.0.0.1:" + server.getAddress().getPort()
                    + "/v1/chat/completions", "pseudo-model", "local-test-key", 5000);
        } else {
            adapter = new DiscussionModel(json, "http://127.0.0.1/v1/chat/completions",
                    "pseudo-model", "local-test-key", 5000, outbound -> {
                        assertThat(outbound.uri().getPath()).isEqualTo("/v1/chat/completions");
                        assertThat(outbound.method()).isEqualTo("POST");
                        assertThat(outbound.headers().firstValue("Content-Type")).contains("application/json");
                        authorization.set(outbound.headers().firstValue("Authorization").orElseThrow());
                        request.set(readBody(outbound.bodyPublisher().orElseThrow()));
                        return new DiscussionModel.ProviderResponse(200, providerBody(modelReply.get()));
                    });
        }
        var calls = new ModelCalls(5000);
        var worker = new DiscussionWorker(rooms, adapter, calls);
        try {
            assertThat(adapter.demo()).isFalse();
            worker.execute(rooms.next(room.id()));
            assertThat(authorization).hasValue("Bearer local-test-key");
            var payload = json.readTree(request.get());
            assertThat(payload.path("model").asText()).isEqualTo("pseudo-model");
            assertThat(payload.at("/messages/0/content").asText()).contains("后端评审员", "replyToSeq");
            var context = json.readTree(payload.at("/messages/1/content").asText());
            assertThat(context.path("projectConstraints").asText()).isEqualTo("仅允许站内确认");
            assertThat(context.path("messages")).hasSize(2);
            assertThat(context.toString()).contains("活动候补背景", "铜牌活动").doesNotContain("另一项目");
            assertThat(view(room).messages().getLast().replyToSeq()).isEqualTo(2L);
            assertThat(rooms.next(room.id()).role()).isEqualTo(Role.QA);

            modelReply.set("{\"body\":\"错误字段类型\",\"replyToSeq\":2.5}");
            worker.execute(rooms.next(room.id()));
            assertThat(view(room).room().turnReason()).isEqualTo("INVALID_MODEL_REPLY");
            assertThat(view(room).messages()).extracting(RoomService.Message::author)
                    .containsExactly("USER", "USER", "BACKEND", "SYSTEM");
        } finally {
            worker.stop();
            calls.stop();
            if (server != null) server.stop(0);
        }
    }

    @Test
    void structuredDraftAdapterBindsProviderSourcesToTheCapturedRoom() throws Exception {
        var room = newRoom("活动候补");
        var other = newRoom("另一个房间");
        send(room, "验证确认和过期并发");
        send(other, "另一房间的内容");
        send(other, "只有另一房间拥有的序号");
        var snapshot = rooms.next(room.id());
        var result = new AtomicReference<>("""
                {"items":[{"kind":"ACCEPTANCE","text":"确认和过期并发","sourceSeqs":[1],"selected":true}]}
                """);
        var adapter = new DiscussionModel(json, "http://127.0.0.1/v1/chat/completions",
                "pseudo-model", "local-test-key", 5000, outbound -> {
                    var request = json.readTree(readBody(outbound.bodyPublisher().orElseThrow()));
                    assertThat(request.at("/messages/0/content").asText()).contains("sourceSeqs", "ACCEPTANCE");
                    var context = json.readTree(request.at("/messages/1/content").asText());
                    assertThat(context.path("messages")).hasSize(1);
                    assertThat(context.toString()).contains("验证确认和过期并发").doesNotContain("另一房间");
                    return new DiscussionModel.ProviderResponse(200, providerBody(result.get()));
                });

        assertThat(adapter.draft(snapshot)).containsExactly(new ReviewService.Item(ReviewService.Kind.ACCEPTANCE,
                "确认和过期并发", List.of(new ReviewService.Source(room.id(), 1L)), false));
        for (String source : List.of("2", "1.5", "1,1")) {
            result.set("""
                    {"items":[{"kind":"ACCEPTANCE","text":"非法来源","sourceSeqs":[%s]}]}
                    """.formatted(source));
            org.assertj.core.api.Assertions.assertThatThrownBy(() -> adapter.draft(snapshot))
                    .isInstanceOf(DiscussionModel.InvalidReply.class);
        }
    }

    private String providerBody(String content) throws JsonProcessingException {
        return json.writeValueAsString(Map.of("choices", new Object[]{Map.of("message", Map.of("content", content))}));
    }

    private static HttpServer bindPseudoProvider() throws Exception {
        try {
            return HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        } catch (SocketException e) {
            assumeFalse("Operation not permitted".equals(e.getMessage()) || "Permission denied".equals(e.getMessage()),
                    "This environment forbids binding a loopback socket");
            throw e;
        }
    }

    private static String readBody(Flow.Publisher<ByteBuffer> publisher) throws Exception {
        var body = new ByteArrayOutputStream();
        var done = new CompletableFuture<String>();
        publisher.subscribe(new Flow.Subscriber<>() {
            @Override public void onSubscribe(Flow.Subscription subscription) {
                subscription.request(Long.MAX_VALUE);
            }

            @Override public void onNext(ByteBuffer buffer) {
                byte[] chunk = new byte[buffer.remaining()];
                buffer.get(chunk);
                body.writeBytes(chunk);
            }

            @Override public void onError(Throwable failure) {
                done.completeExceptionally(failure);
            }

            @Override public void onComplete() {
                done.complete(body.toString(StandardCharsets.UTF_8));
            }
        });
        return done.get(2, TimeUnit.SECONDS);
    }

    private RoomService.Room newRoom(String title) {
        return rooms.create(RoomService.DEFAULT_PROJECT, title);
    }

    private void send(RoomService.Room room, String body) {
        rooms.submit(room.projectId(), room.id(), body, UUID.randomUUID(), null);
    }

    private RoomService.Snapshot view(RoomService.Room room) {
        return rooms.snapshot(room.projectId(), room.id());
    }

    private static Reply stop(String body) {
        return new Reply(body, null, null, true);
    }

    private DiscussionModel fake(TestModel behavior) {
        return new DiscussionModel(json, "", "", "", 5000) {
            @Override Reply respond(Turn turn) throws Exception {
                return behavior.respond(turn);
            }
        };
    }

    private interface TestModel {
        Reply respond(Turn turn) throws Exception;
    }
}
