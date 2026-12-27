package dev.pitayaflow.backend;

import com.fasterxml.jackson.databind.JsonNode;
import jakarta.servlet.http.HttpServletRequest;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.beans.factory.annotation.Autowired;
import dev.pitayaflow.backend.interview.DraftOutlineService;
import dev.pitayaflow.backend.interview.ReviewFollowUpCoachService;

@RestController
@ConditionalOnProperty(name="pf.role",havingValue="api",matchIfMissing=true)
@RequestMapping("/api/v1/media/{mediaId}/review")
final class QuestionReviewController {
    private final QuestionReviewService service;
    private final PracticeService practice;
    private final DraftOutlineService draftOutline;
    private final ReviewFollowUpCoachService followUpCoach;
    private final TranscriptService transcript;
    @Autowired QuestionReviewController(QuestionReviewService service,PracticeService practice,DraftOutlineService draftOutline,ReviewFollowUpCoachService followUpCoach,TranscriptService transcript){this.service=service;this.practice=practice;this.draftOutline=draftOutline;this.followUpCoach=followUpCoach;this.transcript=transcript;}
    QuestionReviewController(QuestionReviewService service,PracticeService practice){this(service,practice,new DraftOutlineService(),new ReviewFollowUpCoachService(),null);}
    private long owner(HttpServletRequest request){return (long)request.getAttribute("pf_user_id");}
    @PostMapping @ResponseStatus(HttpStatus.ACCEPTED)
    Map<String,Object> accept(@PathVariable String mediaId,@RequestHeader("Idempotency-Key") String key,HttpServletRequest request){
        return service.accept(owner(request),mediaId,key);
    }
    @GetMapping("/outline") Map<String,Object> outline(@PathVariable String mediaId,HttpServletRequest request){
        return service.outline(owner(request),mediaId);
    }
    @GetMapping("/draft-outline") Map<String,Object> draftOutline(@PathVariable String mediaId,HttpServletRequest request){
        return service.draftOutline(owner(request),mediaId,draftOutline);
    }
    @PostMapping("/outline/auto-confirm") Map<String,Object> autoConfirm(@PathVariable String mediaId,@RequestBody(required=false) JsonNode body,HttpServletRequest request){
        boolean saveUnknown=body!=null&&body.path("save_unknown_as_revision").asBoolean(false);
        return service.autoConfirmDraftOutline(owner(request),mediaId,draftOutline,saveUnknown,transcript);
    }
    @PutMapping("/outline") Map<String,Object> revise(@PathVariable String mediaId,@RequestBody JsonNode body,HttpServletRequest request){
        return service.reviseOutline(owner(request),mediaId,body);
    }
    @GetMapping List<Map<String,Object>> reports(@PathVariable String mediaId,HttpServletRequest request){
        return service.reports(owner(request),mediaId);
    }
    @GetMapping("/practice") List<PracticeService.Answer> practice(@PathVariable String mediaId,HttpServletRequest request){
        return practice.list(owner(request),mediaId);
    }
    @GetMapping("/{taskId}") Map<String,Object> report(@PathVariable String mediaId,@PathVariable String taskId,HttpServletRequest request){
        return service.report(owner(request),mediaId,taskId);
    }
    @PostMapping("/{taskId}/questions/{questionId}/follow-up") Map<String,Object> followUp(@PathVariable String mediaId,@PathVariable String taskId,
            @PathVariable String questionId,@RequestBody JsonNode body,HttpServletRequest request){
        if(body==null||!body.path("answer_text").isTextual()||body.path("answer_text").asText().length()<1||body.path("answer_text").asText().length()>2000
                ||(body.has("history")&&(!body.path("history").isArray()||body.path("history").size()>4)))throw ApiError.bad("FOLLOW_UP_INPUT_INVALID");
        Map<String,Object> view=service.report(owner(request),mediaId,taskId);
        JsonNode report=(JsonNode)view.get("report");
        JsonNode question=null;
        if(report!=null) {
            for(JsonNode candidate:report.path("questions")) {
                if(questionId.equals(candidate.path("id").asText())) { question=candidate; break; }
            }
        }
        if(question==null)throw ApiError.missing();
        List<Map<String,Object>> history=new java.util.ArrayList<>();
        if(body.path("history").isArray()) {
            for(JsonNode item:body.path("history")) {
                if(item.isObject()) {
                    String encoded=item.toString();
                    if(encoded.length()>2000)throw ApiError.bad("FOLLOW_UP_INPUT_INVALID");
                    history.add(new java.util.LinkedHashMap<>(java.util.Map.of("text",encoded)));
                }
            }
        }
        return followUpCoach.coach(owner(request),question,body.path("answer_text").asText(),history);
    }
    @PutMapping("/{taskId}/practice/{questionId}") Map<String,Object> savePractice(@PathVariable String mediaId,@PathVariable String taskId,
            @PathVariable String questionId,@RequestBody JsonNode body,HttpServletRequest request){
        if(body==null||!body.path("expected_revision").canConvertToLong()||!body.path("text").isTextual())throw ApiError.bad("PRACTICE_INPUT_INVALID");
        if(!Boolean.TRUE.equals(service.report(owner(request),mediaId,taskId).get("practice_editable")))throw ApiError.conflict("PRACTICE_SOURCE_STALE");
        return practice.save(owner(request),mediaId,taskId,questionId,body.path("expected_revision").asLong(),body.path("text").asText());
    }
    @GetMapping(value="/{taskId}/export",produces="text/plain; charset=UTF-8") ResponseEntity<byte[]> export(
            @PathVariable String mediaId,@PathVariable String taskId,HttpServletRequest request){
        byte[] bytes=service.export(owner(request),mediaId,taskId).getBytes(StandardCharsets.UTF_8);
        return ResponseEntity.ok().header(HttpHeaders.CACHE_CONTROL,"private, no-store")
                .contentType(new MediaType("text","plain",StandardCharsets.UTF_8)).body(bytes);
    }
}
