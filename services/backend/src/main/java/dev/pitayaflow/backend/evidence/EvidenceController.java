package dev.pitayaflow.backend.evidence;

import com.fasterxml.jackson.annotation.JsonAlias;
import dev.pitayaflow.backend.ApiError;
import jakarta.servlet.http.HttpServletRequest;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** Authenticated endpoints for claim-evidence verification and multi-mode analysis routing. */
@RestController
@ConditionalOnProperty(name = "pf.role", havingValue = "api", matchIfMissing = true)
@RequestMapping("/api/v1/evidence")
public final class EvidenceController {
    public record VerifyRequest(
            List<EvidenceVerificationService.SourceSegment> segments,
            List<EvidenceVerificationService.ClaimAssertion> claims,
            @JsonAlias("verifier_mode") String mode) {
        public VerifyRequest(List<EvidenceVerificationService.SourceSegment> segments,
                List<EvidenceVerificationService.ClaimAssertion> claims) {
            this(segments, claims, null);
        }
    }

    public record RouteRequest(
            String prompt,
            @JsonAlias("explicit_mode") String mode) {}

    private final HybridEvidenceVerifier verification;
    private final AnalysisModeRouter router;

    public EvidenceController(EvidenceVerificationService verification, AnalysisModeRouter router) {
        this(new HybridEvidenceVerifier(verification), router);
    }

    @Autowired
    public EvidenceController(HybridEvidenceVerifier verification, AnalysisModeRouter router) {
        this.verification = verification;
        this.router = router;
    }

    private static long requireOwner(HttpServletRequest req) {
        if (!(req.getAttribute("pf_user_id") instanceof Long id)) {
            throw ApiError.unauthorized();
        }
        return id;
    }

    @PostMapping("/verify")
    public Map<String, Object> verify(@RequestBody VerifyRequest input, HttpServletRequest req) {
        long owner = requireOwner(req);
        if (input == null || input.claims() == null) {
            throw ApiError.bad("claims list is required");
        }
        return verification.verify(owner, input.segments(), input.claims(), input.mode()).response();
    }

    @PostMapping("/route")
    public Map<String, Object> route(@RequestBody RouteRequest input, HttpServletRequest req) {
        requireOwner(req);
        if (input == null) {
            throw ApiError.bad("request body is required");
        }
        AnalysisModeRouter.RouteDecision decision = router.route(input.prompt(), input.mode());
        List<Map<String, Object>> outline = decision.outline().stream().map(section -> {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("id", section.id());
            item.put("title", section.title());
            item.put("focus", section.focus());
            return item;
        }).toList();

        Map<String, Object> response = new LinkedHashMap<>();
        response.put("mode", decision.mode().name());
        response.put("matched_by", decision.matchedBy());
        response.put("matched_keywords", decision.matchedKeywords());
        response.put("confidence", decision.confidence());
        response.put("outline", outline);
        response.put("allowed_fact_sources", decision.allowedFactSources());
        response.put("advisory_sources", decision.advisorySources());
        return response;
    }
}
