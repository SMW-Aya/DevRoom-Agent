package dev.reviewroom;

import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

@RestController
@RequestMapping("/api")
class RoomController {
    private static final String PROJECT_ROOMS = "/projects/{projectId}/rooms";
    private static final String ROOM = "/rooms/{id}";
    private static final String PROJECT_ROOM = PROJECT_ROOMS + "/{id}";

    record CreateProject(String name, String constraints) {}
    record CreateRoom(String title) {}
    record SubmitMessage(String body, UUID requestId, Long replyToSeq) {}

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

    @GetMapping("/projects")
    List<RoomService.Project> projects() {
        return rooms.listProjects();
    }

    @PostMapping("/projects")
    @ResponseStatus(HttpStatus.CREATED)
    RoomService.Project createProject(@RequestBody CreateProject request) {
        return rooms.createProject(request.name(), request.constraints());
    }

    @GetMapping({"/rooms", PROJECT_ROOMS})
    List<RoomService.Room> list(@PathVariable(required = false) String projectId) {
        return rooms.list(projectOrDefault(projectId));
    }

    @PostMapping({"/rooms", PROJECT_ROOMS})
    @ResponseStatus(HttpStatus.CREATED)
    RoomService.Room create(@PathVariable(required = false) String projectId, @RequestBody CreateRoom request) {
        return rooms.create(projectOrDefault(projectId), request.title());
    }

    @GetMapping({ROOM, PROJECT_ROOM})
    RoomService.Snapshot get(@PathVariable(required = false) String projectId, @PathVariable String id) {
        return rooms.snapshot(projectOrDefault(projectId), id);
    }

    @GetMapping({ROOM + "/messages", PROJECT_ROOM + "/messages"})
    List<RoomService.Message> history(@PathVariable(required = false) String projectId, @PathVariable String id) {
        return rooms.snapshot(projectOrDefault(projectId), id).messages();
    }

    @GetMapping(PROJECT_ROOM + "/messages/{seq}")
    RoomService.Message message(@PathVariable String projectId, @PathVariable String id, @PathVariable long seq) {
        return rooms.scopedMessage(projectId, id, seq).orElseThrow(() ->
                RoomService.problem(HttpStatus.NOT_FOUND, "MESSAGE_NOT_FOUND", "当前项目房间中不存在该消息"));
    }

    @PostMapping({ROOM + "/messages", PROJECT_ROOM + "/messages"})
    ResponseEntity<RoomService.Message> submit(@PathVariable(required = false) String projectId,
                                               @PathVariable String id, @RequestBody SubmitMessage request) {
        var result = rooms.submit(projectOrDefault(projectId), id, request.body(), request.requestId(), request.replyToSeq());
        if (projectId == null) return ResponseEntity.accepted().build();
        return ResponseEntity.status(result.created() ? HttpStatus.CREATED : HttpStatus.OK).body(result.message());
    }

    @PostMapping({ROOM + "/pause", PROJECT_ROOM + "/pause"})
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void pause(@PathVariable(required = false) String projectId, @PathVariable String id) {
        rooms.pause(projectOrDefault(projectId), id);
    }

    @PostMapping({ROOM + "/decision", PROJECT_ROOM + "/decision"})
    @ResponseStatus(HttpStatus.ACCEPTED)
    void decision(@PathVariable(required = false) String projectId, @PathVariable String id) {
        rooms.summarize(projectOrDefault(projectId), id);
    }

    @GetMapping({ROOM + "/events", PROJECT_ROOM + "/events"})
    ResponseEntity<SseEmitter> events(@PathVariable(required = false) String projectId, @PathVariable String id)
            throws IOException {
        String scope = projectOrDefault(projectId);
        var initial = rooms.snapshot(scope, id);
        SseEmitter stream = new SseEmitter(180_000L);
        sendSnapshot(stream, initial);
        AtomicLong last = new AtomicLong(initial.room().revision());
        AtomicLong ticks = new AtomicLong();
        var updater = streams.scheduleWithFixedDelay(() -> {
            try {
                var view = rooms.snapshotIfChanged(scope, id, last.get());
                if (view != null) {
                    sendSnapshot(stream, view);
                    last.set(view.room().revision());
                } else if (ticks.incrementAndGet() % 30 == 0) {
                    stream.send(SseEmitter.event().comment("keepalive"));
                }
            } catch (Exception e) {
                stream.completeWithError(e);
            }
        }, 450, 450, TimeUnit.MILLISECONDS);
        stream.onCompletion(() -> updater.cancel(false));
        stream.onTimeout(() -> updater.cancel(false));
        stream.onError(e -> updater.cancel(false));
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).contentType(MediaType.TEXT_EVENT_STREAM).body(stream);
    }

    private static void sendSnapshot(SseEmitter stream, RoomService.Snapshot view) throws IOException {
        stream.send(SseEmitter.event().id(Long.toString(view.room().revision())).name("snapshot")
                .data(view, MediaType.APPLICATION_JSON));
    }

    private static String projectOrDefault(String projectId) {
        return projectId == null ? RoomService.DEFAULT_PROJECT : projectId;
    }

    @PreDestroy
    void stop() {
        streams.shutdownNow();
    }
}
