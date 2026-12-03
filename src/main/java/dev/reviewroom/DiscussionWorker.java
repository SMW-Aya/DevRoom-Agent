package dev.reviewroom;

import jakarta.annotation.PreDestroy;
import java.net.http.HttpTimeoutException;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeoutException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnProperty(name = "review.worker.enabled", havingValue = "true", matchIfMissing = true)
class DiscussionWorker {
    private static final Logger LOG = LoggerFactory.getLogger(DiscussionWorker.class);
    private static final int CONCURRENCY = ModelCalls.CONCURRENCY;

    private final RoomService rooms;
    private final DiscussionModel model;
    private final ModelCalls calls;
    private final Set<String> active = ConcurrentHashMap.newKeySet();
    private final java.util.concurrent.ExecutorService workers = Executors.newFixedThreadPool(CONCURRENCY);
    DiscussionWorker(RoomService rooms, DiscussionModel model, ModelCalls calls) {
        this.rooms = rooms;
        this.model = model;
        this.calls = calls;
    }

    @Scheduled(fixedDelay = 220)
    void dispatch() {
        for (String id : rooms.unfinished()) {
            if (active.size() >= CONCURRENCY) break;
            if (active.add(id)) workers.submit(() -> run(id));
        }
    }

    private void run(String id) {
        try {
            var turn = rooms.next(id);
            if (turn != null) execute(turn);
        } catch (RuntimeException e) {
            LOG.error("Unable to process discussion for room {}", id, e);
        } finally {
            active.remove(id);
        }
    }

    void execute(RoomService.Turn turn) {
        try {
            rooms.finish(turn, calls.call(() -> model.respond(turn)));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (TimeoutException e) {
            rooms.fail(turn, "MODEL_TIMEOUT");
        } catch (RejectedExecutionException e) {
            rooms.fail(turn, "MODEL_BUSY");
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            String reason = switch (cause) {
                case TimeoutException ignored -> "MODEL_TIMEOUT";
                case HttpTimeoutException ignored -> "MODEL_TIMEOUT";
                case DiscussionModel.InvalidReply ignored -> "INVALID_MODEL_REPLY";
                default -> "MODEL_ERROR";
            };
            LOG.warn("Discussion turn failed for room {} ({})", turn.room().id(), reason);
            rooms.fail(turn, reason);
        }
    }

    @PreDestroy
    void stop() {
        workers.shutdownNow();
    }
}
