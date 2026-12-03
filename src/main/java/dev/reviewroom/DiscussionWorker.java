package dev.reviewroom;

import jakarta.annotation.PreDestroy;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
class DiscussionWorker {
    private static final Logger LOG = LoggerFactory.getLogger(DiscussionWorker.class);
    private final RoomService rooms;
    private final DiscussionModel model;
    private final Set<String> active = ConcurrentHashMap.newKeySet();
    private final java.util.concurrent.ExecutorService workers = Executors.newFixedThreadPool(4);

    DiscussionWorker(RoomService rooms, DiscussionModel model) {
        this.rooms = rooms;
        this.model = model;
    }

    @Scheduled(fixedDelay = 220)
    void dispatch() {
        for (String id : rooms.unfinished()) {
            if (active.size() >= 4) break;
            if (active.add(id)) workers.submit(() -> run(id));
        }
    }

    private void run(String id) {
        RoomService.Turn turn = null;
        try {
            turn = rooms.next(id);
            if (turn != null) rooms.finish(turn, model.respond(turn));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Exception e) {
            LOG.warn("Discussion turn failed for room {} ({})", id, e.getClass().getSimpleName());
            if (turn != null) rooms.fail(turn);
        } finally {
            active.remove(id);
        }
    }

    @PreDestroy
    void stop() {
        workers.shutdownNow();
    }
}
