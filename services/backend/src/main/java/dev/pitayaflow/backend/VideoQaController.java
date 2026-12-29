package dev.pitayaflow.backend;

import com.fasterxml.jackson.databind.JsonNode;
import jakarta.servlet.http.HttpServletRequest;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

/**
 * PF-LV-13: a signed-in learner asks about a published video, reads their own thread, and leaves one
 * piece of feedback per answer. Everything sits under /api/v1, so the identity filter answers an anonymous
 * caller with 401 before any of this runs. The job itself is polled and cancelled through /api/v1/jobs.
 */
@RestController
@ConditionalOnProperty(name="pf.role",havingValue="api",matchIfMissing=true)
@RequestMapping("/api/v1/videos")
final class VideoQaController {
    record AskInput(long sourceVersion,String question,String threadId,String idempotencyKey,JsonNode focus) {}
    record FeedbackInput(String verdict) {}
    private final VideoQaService videoQa;
    VideoQaController(VideoQaService videoQa){this.videoQa=videoQa;}
    private long user(HttpServletRequest request){return (long)request.getAttribute("pf_user_id");}

    @PostMapping("/{id}/qa") @ResponseStatus(HttpStatus.ACCEPTED)
    Map<String,Object> ask(@PathVariable String id,@RequestBody AskInput input,HttpServletRequest request) {
        return videoQa.accept(user(request),id,input.sourceVersion(),input.question(),input.threadId(),input.idempotencyKey(),
                VideoQaFocus.parse(input.focus()));
    }
    @GetMapping("/{id}/qa/threads/{threadId}")
    Map<String,Object> thread(@PathVariable String id,@PathVariable String threadId,HttpServletRequest request) {
        return videoQa.thread(user(request),id,threadId);
    }
    @PutMapping("/{id}/qa/turns/{turnId}/feedback")
    Map<String,Object> feedback(@PathVariable String id,@PathVariable String turnId,@RequestBody FeedbackInput input,HttpServletRequest request) {
        return videoQa.feedback(user(request),id,turnId,input.verdict());
    }
    /** Only for these endpoints: the refusal code (QA_BUSY, THREAD_FULL, …) is returned so the page can explain it. */
    @ExceptionHandler(ApiError.class)
    ResponseEntity<Map<String,Object>> refused(ApiError error) {
        var body=new LinkedHashMap<String,Object>();
        body.put("status",error.getStatusCode().value());body.put("code",error.getReason());
        return ResponseEntity.status(error.getStatusCode()).body(body);
    }
}
