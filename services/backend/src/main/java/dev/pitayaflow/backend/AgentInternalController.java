package dev.pitayaflow.backend;

import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import java.util.Map;
import org.springframework.web.bind.annotation.*;

/**
 * Credential-bound bridge. A loopback request without its one-attempt grant has no authority.
 *
 * <p>PF-JOURNEY-01: this used to exist only in the {@code api} role, while review jobs are published
 * by the {@code worker} role. The transcript an attempt is served is remembered in the process that
 * served it ({@code QuestionReviewService.attemptServed}); with the source read on one process and
 * the publish on the other, every review failed with {@code SERVED_SET_LOST}. Serving the bridge in
 * both roles lets the worker read and publish in the same JVM. Every endpoint still requires the
 * attempt's grant token, so being reachable on the worker port is not a new authorization path.
 */
@RestController
@RequestMapping("/internal/agent")
final class AgentInternalController {
    private final SyntheticSourceService sources;
    private final QuestionReviewService reviews;
    /** PF-LV-13: read_video_units; the served set lives in VideoQaService of this process, like the review's. */
    private final VideoQaService videoQa;
    AgentInternalController(SyntheticSourceService sources,QuestionReviewService reviews,VideoQaService videoQa){this.sources=sources;this.reviews=reviews;this.videoQa=videoQa;}
    @GetMapping("/grants/{attempt}/source")
    JsonNode source(@PathVariable String attempt,@RequestHeader(value=HttpHeaders.AUTHORIZATION,required=false) String authorization,
        @RequestParam("case_id") String caseId,@RequestParam("owner_id") String ownerId) {
        String token=authorization!=null && authorization.startsWith("Bearer ")?authorization.substring(7):null;
        return sources.authorized(attempt,token,caseId,ownerId);
    }
    @PostMapping("/grants/{attempt}/ready")
    void ready(@PathVariable String attempt,@RequestHeader(value=HttpHeaders.AUTHORIZATION,required=false) String authorization,
        @RequestParam("case_id") String caseId,@RequestParam("owner_id") String ownerId) {
        String token=authorization!=null && authorization.startsWith("Bearer ")?authorization.substring(7):null;
        sources.ready(attempt,token,caseId,ownerId);
    }
    @GetMapping("/review/grants/{attempt}/source")
    JsonNode reviewSource(@PathVariable String attempt,@RequestHeader(value=HttpHeaders.AUTHORIZATION,required=false) String authorization,
        @RequestParam("case_id") String mediaId,@RequestParam("owner_id") String ownerId,
        @RequestParam(value="cursor",required=false) String cursor) {
        return reviews.authorized(attempt,bearer(authorization),mediaId,ownerId,cursor);
    }
    @PostMapping("/review/grants/{attempt}/ready")
    ResponseEntity<?> reviewReady(@PathVariable String attempt,@RequestHeader(value=HttpHeaders.AUTHORIZATION,required=false) String authorization,
        @RequestParam("case_id") String mediaId,@RequestParam("owner_id") String ownerId) {
        try { reviews.ready(attempt,bearer(authorization),mediaId,ownerId);return ResponseEntity.ok().build(); }
        catch(ApiError error) {
            String reason=error.getReason()==null?"":error.getReason();
            for(String code:new String[]{"ATTEMPT_UNKNOWN","GRANT_EXPIRED","ATTEMPT_ALREADY_RETURNED"}) {
                if(reason.startsWith(code))return ResponseEntity.status(error.getStatusCode()).body(Map.of("code",code,"message",reason));
            }
            throw error;
        }
    }
    /** PF-LV-13: same path shape as the review tool (pf-tools appends /source); {@code query} is the optional re-search. */
    @GetMapping("/video-qa/grants/{attempt}/source")
    ResponseEntity<?> videoQaSource(@PathVariable String attempt,@RequestHeader(value=HttpHeaders.AUTHORIZATION,required=false) String authorization,
        @RequestParam("case_id") String videoId,@RequestParam("owner_id") String ownerId,
        @RequestParam(value="cursor",required=false) String cursor,@RequestParam(value="query",required=false) String query) {
        try { return ResponseEntity.ok(videoQa.authorized(attempt,bearer(authorization),videoId,ownerId,cursor,query)); }
        catch(ApiError error) { return classified(error); }
    }
    @PostMapping("/video-qa/grants/{attempt}/ready")
    ResponseEntity<?> videoQaReady(@PathVariable String attempt,@RequestHeader(value=HttpHeaders.AUTHORIZATION,required=false) String authorization,
        @RequestParam("case_id") String videoId,@RequestParam("owner_id") String ownerId) {
        try { videoQa.ready(attempt,bearer(authorization),videoId,ownerId);return ResponseEntity.ok().build(); }
        catch(ApiError error) { return classified(error); }
    }
    /** A refusal the plugin or the bridge can classify carries its code in the body; anything else stays the default error. */
    private static ResponseEntity<?> classified(ApiError error) {
        String reason=error.getReason()==null?"":error.getReason();
        for(String code:new String[]{"QUERY_BUDGET_EXCEEDED","TOOL_CALL_LIMIT","ATTEMPT_UNKNOWN","GRANT_EXPIRED","ATTEMPT_ALREADY_RETURNED"}) {
            if(reason.startsWith(code))return ResponseEntity.status(error.getStatusCode()).body(Map.of("code",code,"message",reason));
        }
        throw error;
    }
    private static String bearer(String value){return value!=null&&value.startsWith("Bearer ")?value.substring(7):null;}
}
