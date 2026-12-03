package dev.reviewroom;

import jakarta.annotation.PreDestroy;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

@RestController
@RequestMapping("/api")
class RoomController {
    record CreateRoom(String title) {}
    record SubmitMessage(String body, UUID requestId) {}

    private final RoomService rooms;
    private final DiscussionModel model;
    private final java.util.concurrent.ScheduledExecutorService streams = Executors.newScheduledThreadPool(2);

    RoomController(RoomService rooms, DiscussionModel model) {
        this.rooms = rooms;
        this.model = model;
    }

    @GetMapping("/settings")
    Map<String, Boolean> settings() {
        return Map.of("demo", model.demo());
    }

    @GetMapping("/rooms")
    List<RoomService.Room> list() {
        return rooms.list();
    }

    @PostMapping("/rooms")
    @ResponseStatus(HttpStatus.CREATED)
    RoomService.Room create(@RequestBody CreateRoom request) {
        return rooms.create(request.title());
    }

    @GetMapping("/rooms/{id}")
    RoomService.Snapshot get(@PathVariable String id) {
        return rooms.snapshot(id);
    }

    @PostMapping("/rooms/{id}/messages")
    @ResponseStatus(HttpStatus.ACCEPTED)
    void submit(@PathVariable String id, @RequestBody SubmitMessage request) {
        rooms.submit(id, request.body(), request.requestId());
    }

    @PostMapping("/rooms/{id}/pause")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void pause(@PathVariable String id) {
        rooms.pause(id);
    }

    @PostMapping("/rooms/{id}/decision")
    @ResponseStatus(HttpStatus.ACCEPTED)
    void decision(@PathVariable String id) {
        rooms.summarize(id);
    }

    @GetMapping(value = "/rooms/{id}/events", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    SseEmitter events(@PathVariable String id) {
        rooms.snapshot(id);
        SseEmitter stream = new SseEmitter(180_000L);
        AtomicLong last = new AtomicLong(-1);
        AtomicLong ticks = new AtomicLong();
        var updater = streams.scheduleWithFixedDelay(() -> {
            try {
                var view = rooms.snapshot(id);
                long revision = view.room().revision();
                if (last.getAndSet(revision) != revision) {
                    stream.send(SseEmitter.event().id(Long.toString(revision)).name("snapshot").data(view));
                } else if (ticks.incrementAndGet() % 30 == 0) {
                    stream.send(SseEmitter.event().comment("keepalive"));
                }
            } catch (Exception e) {
                stream.completeWithError(e);
            }
        }, 0, 450, TimeUnit.MILLISECONDS);
        stream.onCompletion(() -> updater.cancel(false));
        stream.onTimeout(() -> updater.cancel(false));
        stream.onError(e -> updater.cancel(false));
        return stream;
    }

    @PreDestroy
    void stop() {
        streams.shutdownNow();
    }
}
