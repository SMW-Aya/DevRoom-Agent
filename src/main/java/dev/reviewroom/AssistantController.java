package dev.reviewroom;

import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/projects/{projectId}/assistant/conversations")
class AssistantController {
    record Goal(String goal) {}
    record Question(String question, UUID requestId) {}
    record ReviewOpening(String title, List<String> backgroundRecordIds, boolean includeProjectConstraints) {}

    private final AssistantService assistant;

    AssistantController(AssistantService assistant) {
        this.assistant = assistant;
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    AssistantService.Conversation create(@PathVariable String projectId) {
        return assistant.create(projectId);
    }

    @GetMapping
    List<AssistantService.Conversation> list(@PathVariable String projectId) {
        return assistant.list(projectId);
    }

    @GetMapping("/{id}")
    AssistantService.Transcript transcript(@PathVariable String projectId, @PathVariable String id) {
        return assistant.transcript(projectId, id);
    }

    @PutMapping("/{id}/goal")
    AssistantService.Conversation goal(@PathVariable String projectId, @PathVariable String id,
                                       @RequestBody Goal request) {
        return assistant.setGoal(projectId, id, request.goal());
    }

    @PostMapping("/{id}/turns")
    AssistantService.Turn ask(@PathVariable String projectId, @PathVariable String id,
                             @RequestBody Question request) {
        return assistant.ask(projectId, id, request.question(), request.requestId());
    }

    @PostMapping("/{id}/rooms")
    @ResponseStatus(HttpStatus.CREATED)
    AssistantService.OpenedRoom openRoom(@PathVariable String projectId, @PathVariable String id,
                                         @RequestBody ReviewOpening request) {
        return assistant.openRoom(projectId, id, request.title(), request.backgroundRecordIds(),
                request.includeProjectConstraints());
    }
}
