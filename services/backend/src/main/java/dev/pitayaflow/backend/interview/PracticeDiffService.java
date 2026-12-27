package dev.pitayaflow.backend.interview;

import dev.pitayaflow.backend.ApiError;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Service;

/**
 * Deterministic, model-free, zero-scoring structured comparison between a candidate's original
 * spoken interview answer and their revised practice draft.
 *
 * <p>Product contract invariants:
 * <ul>
 *   <li>Strictly NO numerical scoring, grading, or pass/fail certification ({@code scoringEnabled = false}).</li>
 *   <li>Sentence-level LCS diff ({@code UNCHANGED} / {@code REMOVED} / {@code ADDED}).</li>
 *   <li>Gap keyword coverage audit checking whether each gap is positively addressed in the revised
 *       draft (disclaimers such as "没用过/不清楚" do not count as positive coverage).</li>
 *   <li>Character count and estimated speaking duration comparison at {@value #SPEAKING_CHARS_PER_MINUTE} chars/min.</li>
 * </ul>
 */
@Service
public final class PracticeDiffService {
    public static final String MODE_DETERMINISTIC_SERVER_DIFF = "DETERMINISTIC_SERVER_DIFF";
    public static final int SPEAKING_CHARS_PER_MINUTE = 240;

    public static final String CHANGE_UNCHANGED = "UNCHANGED";
    public static final String CHANGE_ADDED = "ADDED";
    public static final String CHANGE_REMOVED = "REMOVED";

    public static final String GAP_ADDRESSED = "ADDRESSED";
    public static final String GAP_PARTIALLY_ADDRESSED = "PARTIALLY_ADDRESSED";
    public static final String GAP_STILL_MISSING = "STILL_MISSING";

    private static final int MAX_LCS_SENTENCES = 300;
    private static final Pattern SENTENCE_SPLIT = Pattern.compile("[。！？!?；;\\r\\n]+");
    private static final Pattern WHITESPACE = Pattern.compile("\\s+");
    private static final Pattern ASCII_KEYWORD = Pattern.compile("[a-z0-9][a-z0-9_+#.-]{1,31}");
    private static final Pattern CJK_RUN = Pattern.compile("[\\p{IsHan}]+");
    private static final Pattern IGNORANCE_DISCLAIMER = Pattern.compile(
            "没用过|没有用过|没接触过|没有接触过|不太清楚|不清楚|不了解|不太了解|不知道|忘记了|记不清|没了解过");

    private static final List<String> GAP_FILLER_PHRASES = List.of(
            "未说明", "没有说明", "缺少", "缺失", "未提及", "没有提及", "未提到", "没有提到",
            "未展开", "没有展开", "建议补充", "需要补充", "可以补充", "请补充", "未解释",
            "没有解释", "未量化", "未给出", "没有给出", "未涵盖", "不够具体", "待补充");
    private static final Set<String> ZH_STOP_BIGRAMS = Set.of(
            "如何", "怎么", "什么", "为什", "机制", "原理", "问题", "细节", "情况", "说明",
            "补充", "过程", "方式", "场景", "相关", "具体", "以及", "或者", "没有", "是否", "进行");

    public record SentenceDiffItem(
            String changeType,
            String text,
            @Nullable Integer originalIndex,
            @Nullable Integer revisedIndex) {}

    public record GapCoverageItem(
            String gap,
            String status,
            boolean addressedInOriginal,
            boolean addressedInRevised,
            List<String> matchedKeywords,
            List<String> missingKeywords) {}

    public record LengthComparison(
            int originalCharCount,
            int revisedCharCount,
            int charDelta,
            int originalEstimatedSpeakSeconds,
            int revisedEstimatedSpeakSeconds,
            int speakSecondsDelta,
            int charsPerMinuteBasis) {}

    public record PracticeDiffResult(
            String mode,
            boolean scoringEnabled,
            List<SentenceDiffItem> sentenceDiffs,
            int addedSentenceCount,
            int removedSentenceCount,
            int unchangedSentenceCount,
            List<GapCoverageItem> gapCoverage,
            int addressedGapCount,
            int remainingGapCount,
            LengthComparison lengthComparison) {}

    @Nullable
    private final JdbcTemplate db;

    @Autowired
    public PracticeDiffService(@Nullable JdbcTemplate db) {
        this.db = db;
    }

    public PracticeDiffService() {
        this(null);
    }

    /**
     * Pure deterministic comparison between {@code originalAnswer}, {@code revisedAnswer}, and
     * question {@code gaps}. Never invokes any LLM and never produces a numeric quality score.
     */
    public PracticeDiffResult compare(
            @Nullable String originalAnswer,
            @Nullable String revisedAnswer,
            @Nullable List<String> gaps) {
        String orig = originalAnswer == null ? "" : originalAnswer.strip();
        String rev = revisedAnswer == null ? "" : revisedAnswer.strip();

        List<String> origSentences = splitSentences(orig);
        List<String> revSentences = splitSentences(rev);
        List<SentenceDiffItem> diffs = computeSentenceDiff(origSentences, revSentences);

        int added = 0;
        int removed = 0;
        int unchanged = 0;
        for (SentenceDiffItem item : diffs) {
            switch (item.changeType()) {
                case CHANGE_ADDED -> added++;
                case CHANGE_REMOVED -> removed++;
                default -> unchanged++;
            }
        }

        String positiveOrigText = positiveTextOnly(origSentences);
        String positiveRevText = positiveTextOnly(revSentences);

        List<GapCoverageItem> gapItems = new ArrayList<>();
        int addressedCount = 0;
        int remainingCount = 0;
        if (gaps != null) {
            for (String rawGap : gaps) {
                if (rawGap == null || rawGap.isBlank()) continue;
                String cleanGap = rawGap.strip();
                GapCoverageItem item = evaluateGap(cleanGap, positiveOrigText, positiveRevText);
                gapItems.add(item);
                if (item.addressedInRevised()) {
                    addressedCount++;
                } else {
                    remainingCount++;
                }
            }
        }

        int origChars = countSpokenChars(orig);
        int revChars = countSpokenChars(rev);
        int origSeconds = estimateSpeakSeconds(origChars);
        int revSeconds = estimateSpeakSeconds(revChars);
        LengthComparison length = new LengthComparison(
                origChars,
                revChars,
                revChars - origChars,
                origSeconds,
                revSeconds,
                revSeconds - origSeconds,
                SPEAKING_CHARS_PER_MINUTE);

        return new PracticeDiffResult(
                MODE_DETERMINISTIC_SERVER_DIFF,
                false,
                List.copyOf(diffs),
                added,
                removed,
                unchanged,
                List.copyOf(gapItems),
                addressedCount,
                remainingCount,
                length);
    }

    /**
     * Media-ownership-checked diff helper for {@code POST /api/v1/media/{mediaId}/review/practice-diff}.
     */
    public Map<String, Object> compareForOwnedMedia(
            long ownerId,
            String mediaId,
            @Nullable String questionId,
            @Nullable String originalAnswer,
            @Nullable String revisedAnswer,
            @Nullable List<String> gaps) {
        if (ownerId <= 0) {
            throw ApiError.unauthorized();
        }
        if (mediaId == null || mediaId.isBlank() || mediaId.trim().length() > 64) {
            throw ApiError.missing();
        }
        if (revisedAnswer == null || revisedAnswer.isBlank()) {
            throw ApiError.bad("PRACTICE_INPUT_INVALID");
        }
        String cleanMediaId = mediaId.trim();
        if (db != null) {
            Integer owned = db.queryForObject(
                    "SELECT COUNT(*) FROM pf_media WHERE id=? AND owner_id=? AND status='ACTIVE'",
                    Integer.class, cleanMediaId, ownerId);
            if (owned == null || owned != 1) {
                throw ApiError.missing();
            }
        }

        PracticeDiffResult result = compare(originalAnswer, revisedAnswer, gaps);
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("media_id", cleanMediaId);
        if (questionId != null && !questionId.isBlank()) {
            response.put("question_id", questionId.trim());
        }
        response.put("mode", result.mode());
        response.put("scoring_enabled", result.scoringEnabled());

        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("added_sentence_count", result.addedSentenceCount());
        summary.put("removed_sentence_count", result.removedSentenceCount());
        summary.put("unchanged_sentence_count", result.unchangedSentenceCount());
        summary.put("addressed_gap_count", result.addressedGapCount());
        summary.put("remaining_gap_count", result.remainingGapCount());
        response.put("summary", summary);

        List<Map<String, Object>> diffViews = new ArrayList<>(result.sentenceDiffs().size());
        for (SentenceDiffItem d : result.sentenceDiffs()) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("change_type", d.changeType());
            item.put("text", d.text());
            item.put("original_index", d.originalIndex());
            item.put("revised_index", d.revisedIndex());
            diffViews.add(item);
        }
        response.put("sentence_diffs", diffViews);

        List<Map<String, Object>> gapViews = new ArrayList<>(result.gapCoverage().size());
        for (GapCoverageItem g : result.gapCoverage()) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("gap", g.gap());
            item.put("status", g.status());
            item.put("addressed_in_original", g.addressedInOriginal());
            item.put("addressed_in_revised", g.addressedInRevised());
            item.put("matched_keywords", g.matchedKeywords());
            item.put("missing_keywords", g.missingKeywords());
            gapViews.add(item);
        }
        response.put("gap_coverage", gapViews);

        LengthComparison lc = result.lengthComparison();
        Map<String, Object> lengthView = new LinkedHashMap<>();
        lengthView.put("original_char_count", lc.originalCharCount());
        lengthView.put("revised_char_count", lc.revisedCharCount());
        lengthView.put("char_delta", lc.charDelta());
        lengthView.put("original_estimated_speak_seconds", lc.originalEstimatedSpeakSeconds());
        lengthView.put("revised_estimated_speak_seconds", lc.revisedEstimatedSpeakSeconds());
        lengthView.put("speak_seconds_delta", lc.speakSecondsDelta());
        lengthView.put("chars_per_minute_basis", lc.charsPerMinuteBasis());
        response.put("length_comparison", lengthView);
        return response;
    }

    private static List<String> splitSentences(String text) {
        if (text.isEmpty()) {
            return List.of();
        }
        String[] parts = SENTENCE_SPLIT.split(text);
        List<String> out = new ArrayList<>(parts.length);
        for (String part : parts) {
            String trimmed = part.strip();
            if (!trimmed.isEmpty()) {
                out.add(trimmed);
            }
        }
        return out;
    }

    private static List<SentenceDiffItem> computeSentenceDiff(List<String> orig, List<String> rev) {
        int m = Math.min(orig.size(), MAX_LCS_SENTENCES);
        int n = Math.min(rev.size(), MAX_LCS_SENTENCES);
        String[] normOrig = new String[m];
        String[] normRev = new String[n];
        for (int i = 0; i < m; i++) {
            normOrig[i] = normalizeSentence(orig.get(i));
        }
        for (int j = 0; j < n; j++) {
            normRev[j] = normalizeSentence(rev.get(j));
        }

        int[][] dp = new int[m + 1][n + 1];
        for (int i = m - 1; i >= 0; i--) {
            for (int j = n - 1; j >= 0; j--) {
                if (normOrig[i].equals(normRev[j])) {
                    dp[i][j] = dp[i + 1][j + 1] + 1;
                } else {
                    dp[i][j] = Math.max(dp[i + 1][j], dp[i][j + 1]);
                }
            }
        }

        List<SentenceDiffItem> items = new ArrayList<>(m + n);
        int i = 0;
        int j = 0;
        while (i < m && j < n) {
            if (normOrig[i].equals(normRev[j])) {
                items.add(new SentenceDiffItem(CHANGE_UNCHANGED, rev.get(j), i, j));
                i++;
                j++;
            } else if (dp[i + 1][j] >= dp[i][j + 1]) {
                items.add(new SentenceDiffItem(CHANGE_REMOVED, orig.get(i), i, null));
                i++;
            } else {
                items.add(new SentenceDiffItem(CHANGE_ADDED, rev.get(j), null, j));
                j++;
            }
        }
        while (i < orig.size()) {
            items.add(new SentenceDiffItem(CHANGE_REMOVED, orig.get(i), i, null));
            i++;
        }
        while (j < rev.size()) {
            items.add(new SentenceDiffItem(CHANGE_ADDED, rev.get(j), null, j));
            j++;
        }
        return items;
    }

    private static GapCoverageItem evaluateGap(String gap, String positiveOrigText, String positiveRevText) {
        List<String> keywords = extractGapKeywords(gap);
        if (keywords.isEmpty()) {
            return new GapCoverageItem(gap, GAP_STILL_MISSING, false, false, List.of(), List.of());
        }

        List<String> origMatched = matchKeywords(keywords, positiveOrigText);
        List<String> revMatched = matchKeywords(keywords, positiveRevText);
        List<String> revMissing = new ArrayList<>();
        for (String kw : keywords) {
            if (!revMatched.contains(kw)) {
                revMissing.add(kw);
            }
        }

        boolean addressedOrig = isSufficientlyAddressed(keywords, origMatched);
        boolean addressedRev = isSufficientlyAddressed(keywords, revMatched);
        String status;
        if (addressedRev) {
            status = GAP_ADDRESSED;
        } else if (!revMatched.isEmpty()) {
            status = GAP_PARTIALLY_ADDRESSED;
        } else {
            status = GAP_STILL_MISSING;
        }
        return new GapCoverageItem(
                gap, status, addressedOrig, addressedRev, List.copyOf(revMatched), List.copyOf(revMissing));
    }

    private static boolean isSufficientlyAddressed(List<String> allKeywords, List<String> matched) {
        if (matched.isEmpty()) {
            return false;
        }
        double ratio = (double) matched.size() / allKeywords.size();
        if (ratio >= 0.45) {
            return true;
        }
        // If at least 2 distinct keywords or a specific ASCII technical term plus a CJK term matched.
        return matched.size() >= 2;
    }

    private static List<String> matchKeywords(List<String> keywords, String positiveText) {
        if (positiveText.isEmpty()) {
            return List.of();
        }
        List<String> matched = new ArrayList<>();
        for (String kw : keywords) {
            if (positiveText.contains(kw)) {
                matched.add(kw);
            }
        }
        return matched;
    }

    private static List<String> extractGapKeywords(String rawGap) {
        String cleaned = Normalizer.normalize(rawGap, Normalizer.Form.NFKC).toLowerCase(Locale.ROOT);
        for (String filler : GAP_FILLER_PHRASES) {
            cleaned = cleaned.replace(filler, " ");
        }

        Set<String> keywords = new LinkedHashSet<>();
        Matcher ascii = ASCII_KEYWORD.matcher(cleaned);
        while (ascii.find()) {
            keywords.add(ascii.group());
        }

        Matcher cjk = CJK_RUN.matcher(cleaned);
        while (cjk.find()) {
            String run = cjk.group();
            int[] cp = run.codePoints().toArray();
            if (cp.length == 2) {
                if (!ZH_STOP_BIGRAMS.contains(run)) {
                    keywords.add(run);
                }
            } else if (cp.length >= 3) {
                for (int i = 0; i + 2 <= cp.length && keywords.size() < 16; i++) {
                    String bigram = new String(cp, i, 2);
                    if (!ZH_STOP_BIGRAMS.contains(bigram)) {
                        keywords.add(bigram);
                    }
                }
            }
        }
        return List.copyOf(keywords);
    }

    private static String positiveTextOnly(List<String> sentences) {
        StringBuilder sb = new StringBuilder();
        for (String sentence : sentences) {
            if (IGNORANCE_DISCLAIMER.matcher(sentence).find()) {
                continue;
            }
            sb.append(Normalizer.normalize(sentence, Normalizer.Form.NFKC).toLowerCase(Locale.ROOT)).append('\n');
        }
        return sb.toString();
    }

    private static String normalizeSentence(String sentence) {
        String nfkc = Normalizer.normalize(sentence, Normalizer.Form.NFKC).toLowerCase(Locale.ROOT);
        return WHITESPACE.matcher(nfkc).replaceAll(" ").trim();
    }

    static int countSpokenChars(String text) {
        if (text == null || text.isEmpty()) {
            return 0;
        }
        int count = 0;
        for (int i = 0; i < text.length(); ) {
            int cp = text.codePointAt(i);
            if (!Character.isWhitespace(cp)) {
                count++;
            }
            i += Character.charCount(cp);
        }
        return count;
    }

    static int estimateSpeakSeconds(int charCount) {
        if (charCount <= 0) {
            return 0;
        }
        return Math.max(1, (int) Math.round(charCount * 60.0 / SPEAKING_CHARS_PER_MINUTE));
    }
}
