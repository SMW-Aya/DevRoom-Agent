package dev.reviewroom;

import java.net.http.HttpTimeoutException;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeoutException;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;

import static dev.reviewroom.RoomService.problem;

@RestController
@RequestMapping("/api/projects/{projectId}")
class ReviewController {
    private static final String DRAFTS = "/rooms/{roomId}/drafts";
    private static final String DRAFT = DRAFTS + "/{draftId}";
    private static final String RECORDS = "/review-records";
    private static final String RECORD = RECORDS + "/{recordId}";

    record EditDraft(Long editVersion, List<ReviewService.Item> items) {}
    record ConfirmDraft(Long editVersion) {}
    record SupersedeRecord(String replacementId) {}

    private final ReviewService reviews;
    private final DiscussionModel model;
    private final ModelCalls calls;

    ReviewController(ReviewService reviews, DiscussionModel model, ModelCalls calls) {
        this.reviews = reviews;
        this.model = model;
        this.calls = calls;
    }

    @PostMapping(DRAFTS)
    @ResponseStatus(HttpStatus.CREATED)
    ReviewService.Draft generate(@PathVariable String projectId, @PathVariable String roomId) {
        var snapshot = reviews.capture(projectId, roomId);
        List<ReviewService.Item> items;
        try {
            items = model.demo() ? model.draft(snapshot) : calls.call(() -> model.draft(snapshot));
        } catch (TimeoutException e) {
            throw modelFailure(e);
        } catch (ExecutionException e) {
            throw modelFailure(e.getCause());
        } catch (RejectedExecutionException e) {
            throw problem(HttpStatus.SERVICE_UNAVAILABLE, "MODEL_BUSY", "模型调用队列已满，请稍后重试");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw problem(HttpStatus.SERVICE_UNAVAILABLE, "MODEL_INTERRUPTED", "生成已中断，请重试");
        } catch (Exception e) {
            throw modelFailure(e);
        }
        return reviews.saveGenerated(snapshot, items);
    }

    @GetMapping(DRAFTS)
    List<ReviewService.Draft> drafts(@PathVariable String projectId, @PathVariable String roomId) {
        return reviews.drafts(projectId, roomId);
    }

    @GetMapping(DRAFT)
    ReviewService.Draft draft(@PathVariable String projectId, @PathVariable String roomId, @PathVariable String draftId) {
        return reviews.draft(projectId, roomId, draftId);
    }

    @PutMapping(DRAFT)
    ReviewService.Draft edit(@PathVariable String projectId, @PathVariable String roomId, @PathVariable String draftId,
                             @RequestBody EditDraft request) {
        return reviews.edit(projectId, roomId, draftId, request.editVersion(), request.items());
    }

    @PostMapping(DRAFT + "/confirm")
    ReviewService.Draft confirm(@PathVariable String projectId, @PathVariable String roomId, @PathVariable String draftId,
                                @RequestBody ConfirmDraft request) {
        return reviews.confirm(projectId, roomId, draftId, request.editVersion());
    }

    @GetMapping(RECORDS)
    List<ReviewService.ReviewRecord> records(@PathVariable String projectId,
                                            @RequestParam(defaultValue = "false") boolean includeSuperseded) {
        return reviews.records(projectId, includeSuperseded);
    }

    @PostMapping(RECORD + "/complete")
    ReviewService.ReviewRecord complete(@PathVariable String projectId, @PathVariable String recordId) {
        return reviews.complete(projectId, recordId);
    }

    @PostMapping(RECORD + "/supersede")
    ReviewService.ReviewRecord supersede(@PathVariable String projectId, @PathVariable String recordId,
                                        @RequestBody SupersedeRecord request) {
        return reviews.supersede(projectId, recordId, request.replacementId());
    }

    private static RuntimeException modelFailure(Throwable error) {
        return switch (error) {
            case TimeoutException ignored -> problem(HttpStatus.GATEWAY_TIMEOUT, "MODEL_TIMEOUT", "模型生成超时，请重试");
            case HttpTimeoutException ignored -> problem(HttpStatus.GATEWAY_TIMEOUT, "MODEL_TIMEOUT", "模型生成超时，请重试");
            case DiscussionModel.InvalidReply ignored ->
                    problem(HttpStatus.BAD_GATEWAY, "INVALID_MODEL_DRAFT", "模型返回的条目或引用无效，请重新生成");
            default -> problem(HttpStatus.BAD_GATEWAY, "MODEL_ERROR", "模型生成失败，请重试");
        };
    }
}
