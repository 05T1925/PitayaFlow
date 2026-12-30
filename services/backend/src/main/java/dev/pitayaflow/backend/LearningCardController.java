package dev.pitayaflow.backend;

import com.fasterxml.jackson.annotation.JsonAlias;
import jakarta.servlet.http.HttpServletRequest;
import java.util.List;
import java.util.Map;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/** PF-S5-01: viewer-private handwritten learning cards. All handlers take the
 * owner from the server-injected identity attribute, never from the request body. */
@RestController
@ConditionalOnProperty(name="pf.role",havingValue="api",matchIfMissing=true)
@RequestMapping("/api/v1/learning-cards")
final class LearningCardController {
    private final LearningCardService cards;
    LearningCardController(LearningCardService cards){this.cards=cards;}
    private long owner(HttpServletRequest request){return (long)request.getAttribute("pf_user_id");}

    record CreateInput(String videoId, long sourceVersion, long segmentId, String question, String note,
                       @JsonAlias("source_kind") String sourceKind,
                       @JsonAlias("interview_media_id") String interviewMediaId,
                       @JsonAlias("interview_question_id") String interviewQuestionId,
                       @JsonAlias("interview_gap_text") String interviewGapText) {}
    record ReviseInput(long expectedRevision,String question,String note) {}
    record ReviewInput(String verdict) {}

    @PostMapping(consumes=MediaType.APPLICATION_JSON_VALUE) @ResponseStatus(HttpStatus.CREATED)
    Map<String,Object> create(@RequestBody CreateInput input,HttpServletRequest request){
        if (input.interviewMediaId() == null && input.interviewQuestionId() == null && input.interviewGapText() == null) {
            return cards.create(owner(request), input.videoId(), input.sourceVersion(), input.segmentId(),
                    input.question(), input.note(), input.sourceKind());
        }
        return cards.create(owner(request), input.videoId(), input.sourceVersion(), input.segmentId(),
                input.question(), input.note(), input.sourceKind(), input.interviewMediaId(),
                input.interviewQuestionId(), input.interviewGapText());
    }

    @GetMapping
    List<Map<String, Object>> list(
            HttpServletRequest request,
            @RequestParam(defaultValue = "false") boolean dueOnly,
            @RequestParam(required = false) String interviewMediaId,
            @RequestParam(required = false) String interviewQuestionId,
            @RequestParam(name = "interview_media_id", required = false) String interviewMediaIdSnake,
            @RequestParam(name = "interview_question_id", required = false) String interviewQuestionIdSnake) {
        String mediaId = interviewMediaId != null ? interviewMediaId : interviewMediaIdSnake;
        String questionId = interviewQuestionId != null ? interviewQuestionId : interviewQuestionIdSnake;
        if (mediaId == null && questionId == null) {
            return cards.list(owner(request), dueOnly);
        }
        return cards.list(owner(request), dueOnly, mediaId, questionId);
    }

    @GetMapping("/{id}") Map<String,Object> detail(@PathVariable String id,HttpServletRequest request){
        return cards.detail(owner(request),id);
    }

    @PutMapping("/{id}") Map<String,Object> revise(@PathVariable String id,@RequestBody ReviseInput input,HttpServletRequest request){
        return cards.revise(owner(request),id,input.expectedRevision(),input.question(),input.note());
    }

    @DeleteMapping("/{id}") @ResponseStatus(HttpStatus.NO_CONTENT)
    void delete(@PathVariable String id,HttpServletRequest request){
        cards.delete(owner(request),id);
    }

    @GetMapping("/{id}/source") Map<String,Object> source(@PathVariable String id,HttpServletRequest request){
        return cards.source(owner(request),id);
    }

    @PostMapping("/{id}/review") Map<String,Object> review(@PathVariable String id,@RequestBody ReviewInput input,HttpServletRequest request){
        if(input==null)throw ApiError.bad("request body is required");
        return cards.recordReview(owner(request),id,input.verdict());
    }
}
