package dev.pitayaflow.backend;

import jakarta.servlet.http.HttpServletRequest;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

/**
 * PF-LV-10: author-only narration transcription of a public-video draft. The job itself is read and
 * cancelled through the existing /api/v1/jobs/{id} endpoints.
 */
@RestController
@ConditionalOnProperty(name="pf.role",havingValue="api",matchIfMissing=true)
@RequestMapping("/api/v1/videos")
final class VideoNarrationController {
    record NarrationInput(long sourceVersion,String idempotencyKey) {}
    private final PublicVideoNarration narration;
    VideoNarrationController(PublicVideoNarration narration){this.narration=narration;}
    private long user(HttpServletRequest request){return (long)request.getAttribute("pf_user_id");}

    @PostMapping("/{id}/narration-jobs") @ResponseStatus(HttpStatus.ACCEPTED)
    Map<String,Object> accept(@PathVariable String id,@RequestBody NarrationInput input,HttpServletRequest request){
        return narration.accept(user(request),id,input.sourceVersion(),input.idempotencyKey());
    }
    @GetMapping("/{id}/mine/units") Map<String,Object> units(@PathVariable String id,@RequestParam long sourceVersion,HttpServletRequest request){
        return narration.units(id,user(request),sourceVersion);
    }
    /**
     * Only for these two endpoints: the refusal reason (for example ASR_DURATION_LIMIT) is returned as
     * {@code code} so the page can explain it. Other controllers keep the default error body.
     */
    @ExceptionHandler(ApiError.class)
    ResponseEntity<Map<String,Object>> refused(ApiError error) {
        var body=new LinkedHashMap<String,Object>();
        body.put("status",error.getStatusCode().value());body.put("code",error.getReason());
        return ResponseEntity.status(error.getStatusCode()).body(body);
    }
}
