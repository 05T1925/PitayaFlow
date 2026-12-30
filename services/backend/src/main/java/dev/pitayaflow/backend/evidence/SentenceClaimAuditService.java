package dev.pitayaflow.backend.evidence;

import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Service;

/** Deterministic sentence-to-citation audit layered on top of the evidence verifier. */
@Service
public final class SentenceClaimAuditService {
    public static final String MODE = "SENTENCE_CLAIM_AUDIT";
    public static final String ACTION_SHOW_ORIGINAL_AND_SUGGEST_REWRITE = "SHOW_ORIGINAL_AND_SUGGEST_REWRITE";
    public static final String ACTION_REPLACE_WITH_VERIFIED_QUOTE = "REPLACE_WITH_VERIFIED_QUOTE";
    public static final String ACTION_TARGETED_EVIDENCE_SEARCH = "TARGETED_EVIDENCE_SEARCH";
    public static final String ACTION_REJECT_PUBLISH = "REJECT_PUBLISH";
    public static final String ACTION_ABSTAIN_INSUFFICIENT = "ABSTAIN_INSUFFICIENT";
    public static final String ACTION_NONE = "NONE";

    private static final Pattern SENTENCE_SPLIT = Pattern.compile("(?<=[。！？!?；;\\n\\r])|(?<=\\.)(?=\\s)");
    private static final Pattern INLINE_CITATION = Pattern.compile("\\[([\\w.-]+(?:\\s*[,，]\\s*[\\w.-]+)*)]");

    private final EvidenceVerificationService verifier;

    public record CitedSegment(
            String segmentId,
            String sourceType,
            String text,
            long startMs,
            long endMs) {}

    public record EvidenceVersion(long sourceVersion, long evidenceRevision) {}

    public record SentenceClaim(
            String sentence,
            @JsonProperty("cited_segment_ids") List<String> citedSegmentIds) {
        public SentenceClaim {
            citedSegmentIds = citedSegmentIds == null ? List.of() : citedSegmentIds.stream()
                    .filter(Objects::nonNull).map(String::strip).filter(id -> !id.isEmpty()).distinct().toList();
        }
    }

    public record SentenceAudit(
            String sentence,
            String status,
            @JsonProperty("reason_code") String reasonCode,
            @JsonProperty("recommended_action") String recommendedAction,
            @JsonProperty("cited_segment_ids") List<String> citedSegmentIds) {}

    public record AuditReport(
            String mode,
            List<SentenceAudit> sentences,
            @JsonProperty("supported_count") int supportedCount,
            @JsonProperty("contradicted_count") int contradictedCount,
            @JsonProperty("insufficient_count") int insufficientCount,
            @JsonProperty("targeted_search_queries") List<String> targetedSearchQueries) {}

    public SentenceClaimAuditService(EvidenceVerificationService verifier) {
        this.verifier = verifier;
    }

    /** 无显式标记时，segments 代表调用方已绑定到本段回答的引文组。 */
    public AuditReport audit(String answer, List<CitedSegment> segments) {
        if (answer != null && INLINE_CITATION.matcher(answer).find()) {
            return auditClaims(splitAnswer(answer), segments);
        }
        List<String> ids = segments == null ? List.of() : segments.stream().filter(Objects::nonNull)
                .map(CitedSegment::segmentId).toList();
        return auditClaims(List.of(new SentenceClaim(answer, ids)), segments);
    }

    public AuditReport auditClaims(List<SentenceClaim> claims, List<CitedSegment> segments) {
        return evaluateClaims(claims, segments, false);
    }

    public AuditReport auditClaims(List<SentenceClaim> claims, List<CitedSegment> segments,
            EvidenceVersion frozen, EvidenceVersion current) {
        return evaluateClaims(claims, segments, frozen == null || !frozen.equals(current));
    }

    private AuditReport evaluateClaims(List<SentenceClaim> claims, List<CitedSegment> segments, boolean stale) {
        Map<String, CitedSegment> byId = index(segments);
        List<SentenceAudit> audited = new ArrayList<>();
        if (claims != null) {
            for (SentenceClaim claim : claims) {
                if (claim.sentence() == null || claim.sentence().isBlank()) continue;
                // 已由调用方绑定的引文不能被原文中的方括号重新指向其他段落。
                for (String sentence : SENTENCE_SPLIT.split(claim.sentence().strip())) {
                    if (sentence.isBlank()) continue;
                    SentenceClaim part = new SentenceClaim(sentence.strip(), claim.citedSegmentIds());
                    audited.add(stale ? reject(part, "VERSION_DRIFT") : evaluate(part, byId));
                }
            }
        }
        return summarize(audited);
    }

    private static Map<String, CitedSegment> index(List<CitedSegment> segments) {
        Map<String, CitedSegment> byId = new LinkedHashMap<>();
        if (segments != null) {
            for (CitedSegment segment : segments) {
                if (segment == null || segment.segmentId() == null || segment.segmentId().isBlank()) continue;
                String id = segment.segmentId().strip();
                if (byId.containsKey(id) && !segment.equals(byId.get(id))) {
                    throw new IllegalArgumentException("conflicting evidence for segment id");
                }
                byId.put(id, segment);
            }
        }
        return byId;
    }

    public List<SentenceClaim> splitAnswer(@Nullable String answer) {
        if (answer == null || answer.isBlank()) return List.of();
        List<SentenceClaim> out = new ArrayList<>();
        for (String raw : SENTENCE_SPLIT.split(answer.strip())) {
            var matcher = INLINE_CITATION.matcher(raw);
            List<String> ids = new ArrayList<>();
            while (matcher.find()) ids.addAll(List.of(matcher.group(1).split("[,，]")));
            String text = matcher.replaceAll("").strip();
            if (!text.isEmpty()) {
                out.add(new SentenceClaim(text, ids));
            } else if (!ids.isEmpty() && !out.isEmpty()) {
                SentenceClaim previous = out.removeLast();
                ids.addAll(previous.citedSegmentIds());
                out.add(new SentenceClaim(previous.sentence(), ids));
            }
        }
        return out;
    }

    private SentenceAudit evaluate(SentenceClaim claim, Map<String, CitedSegment> byId) {
        List<String> ids = claim.citedSegmentIds();
        if (ids.isEmpty()) return gap(claim, "UNGROUNDED_CLAIM");
        List<CitedSegment> cited = ids.stream().map(byId::get).filter(Objects::nonNull).toList();
        if (cited.isEmpty()) return gap(claim, "SEGMENT_NOT_FOUND");
        if (cited.stream().anyMatch(segment -> !verifier.allowsSourceType(segment.sourceType()))) {
            return reject(claim, "FORBIDDEN_SOURCE_TYPE");
        }
        if (cited.size() != ids.size()) return gap(claim, "PARTIAL_CITATION_GAP");
        if (cited.stream().anyMatch(segment -> segment.text() == null || segment.text().isBlank())) {
            return gap(claim, ids.size() == 1 ? "QUOTE_NOT_FOUND" : "PARTIAL_CITATION_GAP");
        }
        String text = cited.stream().map(CitedSegment::text).map(String::strip).collect(Collectors.joining("\n"));
        // 逐句摘录只核对该句，避免相邻句的否定或条件影响本句。
        if (cited.size() == 1 && SENTENCE_SPLIT.splitAsStream(text).map(String::strip).anyMatch(claim.sentence()::equals)) {
            text = claim.sentence();
        }
        CitedSegment first = cited.getFirst();
        var group = new EvidenceVerificationService.SourceSegment(first.segmentId(), first.sourceType(), text,
                cited.stream().mapToLong(CitedSegment::startMs).min().orElseThrow(),
                cited.stream().mapToLong(CitedSegment::endMs).max().orElseThrow());
        var assertion = new EvidenceVerificationService.ClaimAssertion("sentence", group.segmentId(), text, claim.sentence(), null);
        var verdict = verifier.verifyClaims(List.of(group), List.of(assertion)).verdicts().getFirst();
        return new SentenceAudit(claim.sentence(), verdict.status(), verdict.reasonCode(), actionFor(verdict.reasonCode()), ids);
    }

    private static SentenceAudit reject(SentenceClaim claim, String reason) {
        return new SentenceAudit(claim.sentence(), EvidenceVerificationService.STATUS_CONTRADICTED,
                reason, ACTION_REJECT_PUBLISH, claim.citedSegmentIds());
    }

    private static SentenceAudit gap(SentenceClaim claim, String reason) {
        return new SentenceAudit(claim.sentence(), EvidenceVerificationService.STATUS_INSUFFICIENT,
                reason, ACTION_TARGETED_EVIDENCE_SEARCH, claim.citedSegmentIds());
    }

    private static String actionFor(String reason) {
        return switch (reason) {
            case "VERIFIED" -> ACTION_NONE;
            case "CONDITION_OMITTED", "CONDITIONAL_TO_FACT" -> ACTION_SHOW_ORIGINAL_AND_SUGGEST_REWRITE;
            case "NUMERIC_MISMATCH", "ANTONYM_CONFLICT", "POLARITY_REVERSAL", "NEGATED_BOUNDARY" ->
                    ACTION_REPLACE_WITH_VERIFIED_QUOTE;
            case "QUOTE_NOT_FOUND", "SEGMENT_NOT_FOUND", "UNGROUNDED_CLAIM", "UNGROUNDED_ENTITY",
                    "UNGROUNDED_NUMERIC", "PARTIAL_CITATION_GAP", "PARTIAL_BOUNDARY" -> ACTION_TARGETED_EVIDENCE_SEARCH;
            default -> ACTION_REJECT_PUBLISH;
        };
    }

    /** 每次仅在同一授权快照中补一条相关原文，新增片段必须通过联合核验。 */
    public AuditReport supplement(AuditReport report, List<CitedSegment> snapshot, int remainingRequests) {
        Map<String, CitedSegment> available = index(snapshot);
        List<SentenceAudit> results = new ArrayList<>();
        for (SentenceAudit sentence : report.sentences()) {
            if (!ACTION_TARGETED_EVIDENCE_SEARCH.equals(sentence.recommendedAction())) {
                results.add(sentence);
                continue;
            }
            if (remainingRequests > 0) {
                remainingRequests--;
                sentence = searchAndVerify(sentence, available);
            }
            if (ACTION_TARGETED_EVIDENCE_SEARCH.equals(sentence.recommendedAction())) {
                sentence = new SentenceAudit(sentence.sentence(), EvidenceVerificationService.STATUS_INSUFFICIENT,
                        sentence.reasonCode(), ACTION_ABSTAIN_INSUFFICIENT, sentence.citedSegmentIds());
            }
            results.add(sentence);
        }
        return summarize(results);
    }

    private SentenceAudit searchAndVerify(SentenceAudit sentence, Map<String, CitedSegment> available) {
        List<String> ids = new ArrayList<>(sentence.citedSegmentIds());
        if ("SEGMENT_NOT_FOUND".equals(sentence.reasonCode()) || "PARTIAL_CITATION_GAP".equals(sentence.reasonCode())) {
            return evaluate(new SentenceClaim(sentence.sentence(), ids), available);
        }
        Set<String> missing = new LinkedHashSet<>(EvidenceVerificationService.extractContentTokens(sentence.sentence()));
        for (String id : ids) {
            CitedSegment cited = available.get(id);
            if (cited == null || cited.text() == null) return sentence;
            missing.removeAll(EvidenceVerificationService.extractContentTokens(cited.text()));
        }
        int bestScore = 0;
        String bestId = null;
        for (CitedSegment candidate : available.values()) {
            if (ids.contains(candidate.segmentId()) || !verifier.allowsSourceType(candidate.sourceType())
                    || candidate.text() == null || candidate.text().isBlank()) continue;
            Set<String> terms = EvidenceVerificationService.extractContentTokens(candidate.text());
            int score = (int) missing.stream().filter(terms::contains).count();
            if (score > bestScore) {
                bestScore = score;
                bestId = candidate.segmentId();
            }
        }
        if (bestId == null) return sentence;
        ids.add(bestId);
        return evaluate(new SentenceClaim(sentence.sentence(), ids), available);
    }

    private static AuditReport summarize(List<SentenceAudit> sentences) {
        int supported = 0;
        int contradicted = 0;
        var queries = new LinkedHashSet<String>();
        for (SentenceAudit sentence : sentences) {
            if (EvidenceVerificationService.STATUS_SUPPORTED.equals(sentence.status())) supported++;
            if (EvidenceVerificationService.STATUS_CONTRADICTED.equals(sentence.status())) contradicted++;
            if (ACTION_TARGETED_EVIDENCE_SEARCH.equals(sentence.recommendedAction())) {
                String query = EvidenceVerificationService.extractContentTokens(sentence.sentence()).stream()
                        .limit(8)
                        .collect(Collectors.joining(" "));
                if (!query.isBlank()) queries.add(query);
            }
        }
        return new AuditReport(MODE, List.copyOf(sentences), supported, contradicted,
                sentences.size() - supported - contradicted, List.copyOf(queries));
    }
}
