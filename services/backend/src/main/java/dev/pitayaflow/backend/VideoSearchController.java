package dev.pitayaflow.backend;

import jakarta.servlet.http.HttpServletRequest;
import java.util.Map;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * PF-LV-12: in-video search. {@code /search} has the visibility of {@code GET /{id}/segments}
 * (PUBLISHED at the requested version); {@code /mine/search} is the owner's (a 404 for anyone else).
 */
@RestController
@ConditionalOnProperty(name="pf.role",havingValue="api",matchIfMissing=true)
@RequestMapping("/api/v1/videos")
final class VideoSearchController {
    private final VideoSearchService search;
    VideoSearchController(VideoSearchService search){this.search=search;}
    private long user(HttpServletRequest request){return (long)request.getAttribute("pf_user_id");}

    @GetMapping("/{id}/search") Map<String,Object> search(@PathVariable String id,@RequestParam long sourceVersion,
            @RequestParam(required=false) String q,@RequestParam(required=false) String mode,HttpServletRequest request){
        return search.search(id,sourceVersion,q,mode,VideoSearchService.Viewer.learner(user(request)));
    }
    @GetMapping("/{id}/mine/search") Map<String,Object> ownSearch(@PathVariable String id,@RequestParam long sourceVersion,
            @RequestParam(required=false) String q,@RequestParam(required=false) String mode,HttpServletRequest request){
        return search.search(id,sourceVersion,q,mode,VideoSearchService.Viewer.owner(user(request)));
    }
}
