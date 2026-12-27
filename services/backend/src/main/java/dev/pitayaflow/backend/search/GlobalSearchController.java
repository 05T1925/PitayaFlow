package dev.pitayaflow.backend.search;

import jakarta.servlet.http.HttpServletRequest;
import java.util.Map;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** Exposes MySQL 8.4 FULLTEXT ngram global search across public videos, segments, and owned interviews. */
@RestController
@ConditionalOnProperty(name = "pf.role", havingValue = "api", matchIfMissing = true)
@RequestMapping("/api/v1/search")
public final class GlobalSearchController {
    private final GlobalSearchService searchService;

    @Autowired
    public GlobalSearchController(GlobalSearchService searchService) {
        this.searchService = searchService;
    }

    @GetMapping
    public Map<String, Object> search(
            @RequestParam("q") String query,
            @RequestParam(name = "scope", required = false, defaultValue = "all") String scope,
            @RequestParam(name = "limit", required = false, defaultValue = "10") Integer limit,
            HttpServletRequest request) {
        Object attr = request.getAttribute("pf_user_id");
        Long viewerId = attr instanceof Number n ? n.longValue() : null;
        return searchService.search(viewerId, query, scope, limit);
    }

    @GetMapping("/suggest")
    public Map<String, Object> suggest(
            @RequestParam("q") String query,
            @RequestParam(name = "limit", required = false, defaultValue = "8") Integer limit) {
        return searchService.suggest(query, limit);
    }

    @GetMapping("/trending")
    public Map<String, Object> trending(
            @RequestParam(name = "limit", required = false, defaultValue = "8") Integer limit) {
        return searchService.trendingQueries(limit);
    }
}
