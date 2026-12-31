package dev.pitayaflow.backend.evidence;

import dev.pitayaflow.backend.evidence.SentenceClaimAuditService.CitedSegment;
import dev.pitayaflow.backend.evidence.SentenceClaimAuditService.SentenceClaim;
import java.text.Normalizer;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/** Additional checks for a published video answer, over this claim's verified citations only. */
public final class VideoQaGrounding {
    private static final Pattern HAN = Pattern.compile("\\p{IsHan}");
    private static final Pattern IDENTIFIER = Pattern.compile("(?<![a-zA-Z0-9])[a-zA-Z][a-zA-Z0-9]*(?:\\.\\d+)*");
    private static final Pattern STRONG_NAME = Pattern.compile(".*(?:[A-Z]{2}|[a-z][A-Z]|[0-9]).*");
    private static final Set<String> GENERIC_SUBJECTS = Set.of(
            "it", "that", "this", "these", "those", "we", "they", "he", "she", "one", "the", "a", "an");

    private VideoQaGrounding() {}

    public static boolean consistent(SentenceClaimAuditService audit, String answer, List<CitedSegment> sources) {
        if (sources.isEmpty()) return false;
        var claim = new SentenceClaim(answer, sources.stream().map(CitedSegment::segmentId).toList());
        var report = audit.auditClaims(List.of(claim), sources);
        String evidence = Normalizer.normalize(sources.stream().map(CitedSegment::text).collect(Collectors.joining("\n")),
                Normalizer.Form.NFKC);
        boolean sourceHan = HAN.matcher(evidence).find();
        for (var part : report.sentences()) {
            String text = Normalizer.normalize(part.sentence(), Normalizer.Form.NFKC);
            boolean translated = sourceHan != HAN.matcher(text).find();
            var relation = evidence.contains(text) ? VideoQaRelations.Support.UNKNOWN
                    : VideoQaRelations.check(evidence, text,
                            (clause, assertion) -> clauseSupported(audit, sources, clause, assertion));
            if (relation == VideoQaRelations.Support.MISMATCH) return false;
            boolean localPolarity = "POLARITY_REVERSAL".equals(part.reasonCode())
                    && relation == VideoQaRelations.Support.MATCH && translated
                    && (sources.size() > 1 || evidence.matches("(?s).*([。!?]|[.]\\s).*\\S.*"));
            if ((EvidenceVerificationService.STATUS_CONTRADICTED.equals(part.status()) && !localPolarity)
                    || "UNGROUNDED_NUMERIC".equals(part.reasonCode()) || "UNGROUNDED_ENTITY".equals(part.reasonCode())) {
                return false;
            }
            if ("UNGROUNDED_CLAIM".equals(part.reasonCode()) && sourceHan == HAN.matcher(text).find()) return false;
            if (translated && !conceptsSupported(evidence, text, relation)) return false;
            if (!evidence.contains(text) && (!numbersSupported(evidence, text) || !namesSupported(evidence, text))) {
                return false;
            }
        }
        return !report.sentences().isEmpty();
    }

    /** Do not mistake a translated term for a quote. Check against the actual cited descriptions. */
    private static boolean conceptsSupported(String evidence, String text, VideoQaRelations.Support relation) {
        var hints = VideoQaVocabulary.assertions(text.toLowerCase(Locale.ROOT));
        String source = evidence.toLowerCase(Locale.ROOT);
        boolean any = relation == VideoQaRelations.Support.MATCH;
        for (var hint : hints) {
            if (hint.appearsIn(source)) {
                any = true;
            } else if (hint.required()) {
                return false;
            }
        }
        if (any || !hints.isEmpty()) return any;
        // An unrecognized translation still needs a verifiable bridge. A shared product name
        // or canonical measurement is weaker than semantic entailment, but better than no anchor.
        var words = IDENTIFIER.matcher(text);
        while (words.find()) {
            String token = words.group();
            String key = token.toLowerCase(Locale.ROOT);
            if (key.length() < 2 || VideoQaVocabulary.isUnit(key) || GENERIC_SUBJECTS.contains(key)) continue;
            if (!Character.isUpperCase(token.charAt(0)) && !STRONG_NAME.matcher(token).matches()) continue;
            if (VideoQaVocabulary.contains(source, key)) return true;
            if (VideoQaVocabulary.aliases(key, token).stream()
                    .anyMatch(alias -> VideoQaVocabulary.contains(source, alias))) {
                return true;
            }
        }
        return EvidenceVerificationService.extractQuantities(text).stream()
                .anyMatch(value -> !"BARE".equals(value.dimension())) && numbersSupported(evidence, text);
    }

    private static boolean clauseSupported(SentenceClaimAuditService audit, List<CitedSegment> sources,
            String evidence, String text) {
        if (!namesSupported(evidence, text) || !numbersSupported(evidence, text)) return false;
        var cited = sources.stream().filter(s -> Normalizer.normalize(s.text(), Normalizer.Form.NFKC)
                .contains(evidence)).findFirst().orElseThrow();
        var fragment = new CitedSegment(cited.segmentId(), cited.sourceType(), evidence, cited.startMs(), cited.endMs());
        var claim = new SentenceClaim(text, List.of(cited.segmentId()));
        var checked = audit.auditClaims(List.of(claim), List.of(fragment)).sentences();
        if (checked.isEmpty() || checked.stream().anyMatch(part ->
                EvidenceVerificationService.STATUS_CONTRADICTED.equals(part.status())
                        || "UNGROUNDED_NUMERIC".equals(part.reasonCode())
                        || "UNGROUNDED_ENTITY".equals(part.reasonCode()))) {
            return false;
        }
        if (HAN.matcher(text).find() == HAN.matcher(evidence).find()) return true;
        String source = evidence.toLowerCase(Locale.ROOT);
        return VideoQaVocabulary.assertions(text.toLowerCase(Locale.ROOT)).stream()
                .filter(VideoQaVocabulary.Hint::required).allMatch(hint -> hint.appearsIn(source));
    }

    /** Check even bare values; reuse the verifier's canonical units (e.g. 250 ms = 0.25 s). */
    private static boolean numbersSupported(String evidence, String claim) {
        var values = EvidenceVerificationService.extractQuantities(claim);
        if (values.isEmpty()) return true;
        var source = EvidenceVerificationService.extractQuantities(evidence);
        return values.stream().allMatch(value -> source.stream().anyMatch(given ->
                given.dimension().equals(value.dimension())
                        && EvidenceVerificationService.approximatelyEqual(given.canonicalValue(), value.canonicalValue())));
    }

    /** Check short claims too. A Chinese explanation may preserve an English proper name or initialism. */
    private static boolean namesSupported(String evidence, String claim) {
        boolean mixed = HAN.matcher(claim).find();
        var names = IDENTIFIER.matcher(claim);
        Set<String> present = null;
        while (names.find()) {
            String word = names.group();
            boolean title = Character.isUpperCase(word.charAt(0));
            if (word.length() < 2 || !STRONG_NAME.matcher(word).matches()
                    && !(mixed && title)
                    && !(title && !mixed && substitutedSubject(evidence, claim, names.start(), names.end()))) {
                continue;
            }
            String key = word.toLowerCase(Locale.ROOT);
            if (VideoQaVocabulary.isUnit(key)) continue;
            if (present == null) {
                present = IDENTIFIER.matcher(evidence).results()
                        .map(match -> match.group().toLowerCase(Locale.ROOT)).collect(Collectors.toSet());
                // Never manufacture e.g. GC from the initials of two unrelated words.
            }
            if (!present.contains(key) && VideoQaVocabulary.aliases(key, word).stream()
                    .noneMatch(alias -> VideoQaVocabulary.contains(evidence.toLowerCase(Locale.ROOT), alias))) {
                return false;
            }
        }
        return true;
    }

    // Short English subject swaps can evade a word-overlap threshold. Only treat sentence-initial
    // capitalization as a name signal when the predicate was copied from a different subject.
    private static boolean substitutedSubject(String evidence, String claim, int start, int end) {
        if (start != 0 || GENERIC_SUBJECTS.contains(claim.substring(0, end).toLowerCase(Locale.ROOT))) {
            return false;
        }
        String predicate = claim.substring(end).stripTrailing().replaceFirst("[.!?。]+$", "");
        if (predicate.isEmpty() || !Character.isWhitespace(predicate.charAt(0))
                || IDENTIFIER.matcher(predicate).results().limit(2).count() < 2) return false;
        return evidence.toLowerCase(Locale.ROOT).contains(predicate.toLowerCase(Locale.ROOT));
    }
}
