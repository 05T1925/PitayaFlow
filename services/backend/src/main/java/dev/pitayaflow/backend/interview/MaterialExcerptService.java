package dev.pitayaflow.backend.interview;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.pitayaflow.backend.ApiError;
import java.nio.charset.StandardCharsets;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Comparator;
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
 * Versioned per-question material excerpt paging for long interview background documents
 * (e.g., 90,000 CJK characters) without modifying frozen review protocol files.
 *
 * <p>Guarantees:
 * <ul>
 *   <li>Strict UTF-8 byte budget enforcement (default {@value #DEFAULT_MAX_UTF8_BYTES} bytes, hard
 *       ceiling {@value #HARD_MAX_UTF8_BYTES} bytes, safely below the 262,144-byte tool cliff).</li>
 *   <li>Exact source character offsets ({@code materialText.substring(charStart, charEnd)} matches
 *       {@code excerptText} verbatim) bound to {@code materialVersion} and {@code materialSha256}.</li>
 *   <li>Explicit {@code truncated_material_bytes} disclosure — never silently drops pages.</li>
 * </ul>
 */
@Service
public final class MaterialExcerptService {
    public static final int DEFAULT_MAX_UTF8_BYTES = 8_192;
    public static final int MIN_MAX_UTF8_BYTES = 128;
    public static final int HARD_MAX_UTF8_BYTES = 65_536;
    public static final int DSH_TOOL_RESPONSE_LIMIT_BYTES = 262_144;

    private static final int MAX_PARAGRAPH_UTF8_BYTES = 1_536;
    private static final Pattern ASCII_TERM = Pattern.compile("[a-z0-9][a-z0-9_+#.-]{1,31}");
    private static final Pattern CJK_RUN = Pattern.compile("[\\p{IsHan}]+");
    private static final Pattern HEADING_LINE = Pattern.compile(
            "^(?:#{1,6}\\s+.+|第[一二三四五六七八九十0-9]+[章节部分].*|[一二三四五六七八九十]+[、.].+|【[^】]{1,40}】.*)$");
    private static final Set<String> ZH_STOP_BIGRAMS = Set.of(
            "什么", "怎么", "如何", "为什", "一下", "这个", "那个", "可以", "请问",
            "介绍", "说说", "讲讲", "聊一", "聊聊", "问题", "方面", "主要", "具体", "就是");

    public record MaterialExcerpt(
            int paragraphIndex,
            @Nullable String sectionHeading,
            int charStart,
            int charEnd,
            int utf8Bytes,
            double relevanceScore,
            List<String> matchedTerms,
            String excerptText) {}

    public record ExcerptPageResult(
            long materialVersion,
            String materialSha256,
            int totalMaterialChars,
            int totalMaterialUtf8Bytes,
            int maxUtf8Bytes,
            int selectedUtf8Bytes,
            int truncatedMaterialBytes,
            boolean truncated,
            double utf8BudgetUtilization,
            int totalParagraphs,
            List<MaterialExcerpt> excerpts) {}

    @Nullable
    private final JdbcTemplate db;
    private final ObjectMapper mapper;

    @Autowired
    public MaterialExcerptService(@Nullable JdbcTemplate db, ObjectMapper mapper) {
        this.db = db;
        this.mapper = mapper == null ? new ObjectMapper() : mapper;
    }

    public MaterialExcerptService() {
        this(null, new ObjectMapper());
    }

    public ExcerptPageResult selectExcerptsForQuestion(
            String materialText,
            long materialVersion,
            String materialSha256,
            String questionText) {
        return selectExcerptsForQuestion(
                materialText, materialVersion, materialSha256, questionText, DEFAULT_MAX_UTF8_BYTES);
    }

    /**
     * Rank and select versioned material paragraphs most relevant to {@code questionText} within
     * {@code maxUtf8Bytes}, preserving exact character offsets and explicitly reporting truncated bytes.
     */
    public ExcerptPageResult selectExcerptsForQuestion(
            String materialText,
            long materialVersion,
            String materialSha256,
            String questionText,
            int maxUtf8Bytes) {
        if (materialVersion < 1) {
            throw ApiError.bad("material_version must be >= 1");
        }
        String safeSha = materialSha256 == null ? "" : materialSha256.trim();
        String safeText = materialText == null ? "" : materialText;
        int budget = maxUtf8Bytes <= 0
                ? DEFAULT_MAX_UTF8_BYTES
                : Math.max(MIN_MAX_UTF8_BYTES, Math.min(maxUtf8Bytes, HARD_MAX_UTF8_BYTES));

        int totalChars = safeText.length();
        int totalBytes = utf8Length(safeText);
        if (safeText.isBlank()) {
            return new ExcerptPageResult(
                    materialVersion, safeSha, totalChars, totalBytes, budget, 0, totalBytes,
                    totalBytes > 0, 0.0, 0, List.of());
        }

        List<ParagraphSpan> paragraphs = segmentParagraphs(safeText);
        List<QueryTerm> queryTerms = extractQueryTerms(questionText);

        List<ScoredParagraph> scored = new ArrayList<>(paragraphs.size());
        for (ParagraphSpan para : paragraphs) {
            String slice = safeText.substring(para.charStart(), para.charEnd());
            ScoreDetail detail = scoreParagraph(slice, para.sectionHeading(), queryTerms);
            scored.add(new ScoredParagraph(para, slice, utf8Length(slice), detail.score(), detail.matchedTerms()));
        }

        scored.sort(Comparator
                .comparingDouble(ScoredParagraph::score).reversed()
                .thenComparingInt(sp -> sp.span().paragraphIndex()));

        List<MaterialExcerpt> selected = new ArrayList<>();
        int usedBytes = 0;
        for (ScoredParagraph candidate : scored) {
            int remaining = budget - usedBytes;
            if (remaining <= 0) {
                break;
            }
            if (candidate.utf8Bytes() <= remaining) {
                selected.add(new MaterialExcerpt(
                        candidate.span().paragraphIndex(),
                        candidate.span().sectionHeading(),
                        candidate.span().charStart(),
                        candidate.span().charEnd(),
                        candidate.utf8Bytes(),
                        round4(candidate.score()),
                        candidate.matchedTerms(),
                        candidate.text()));
                usedBytes += candidate.utf8Bytes();
            } else if (selected.isEmpty()) {
                // Ensure the highest-ranked paragraph still yields a valid prefix excerpt within budget.
                int fittedEnd = fitUtf8EndOffset(safeText, candidate.span().charStart(), candidate.span().charEnd(), remaining);
                if (fittedEnd > candidate.span().charStart()) {
                    String fittedText = safeText.substring(candidate.span().charStart(), fittedEnd);
                    int fittedBytes = utf8Length(fittedText);
                    selected.add(new MaterialExcerpt(
                            candidate.span().paragraphIndex(),
                            candidate.span().sectionHeading(),
                            candidate.span().charStart(),
                            fittedEnd,
                            fittedBytes,
                            round4(candidate.score()),
                            candidate.matchedTerms(),
                            fittedText));
                    usedBytes += fittedBytes;
                }
                break;
            }
        }

        int truncatedBytes = Math.max(0, totalBytes - usedBytes);
        double utilization = round4((double) usedBytes / budget);
        return new ExcerptPageResult(
                materialVersion,
                safeSha,
                totalChars,
                totalBytes,
                budget,
                usedBytes,
                truncatedBytes,
                truncatedBytes > 0,
                utilization,
                paragraphs.size(),
                List.copyOf(selected));
    }

    /**
     * Load the owner's selected review materials for {@code mediaId} and compute versioned per-question
     * excerpts within an aggregate UTF-8 byte budget.
     */
    public Map<String, Object> previewForOwnedMedia(
            long ownerId,
            String mediaId,
            String questionText,
            @Nullable String materialIdFilter,
            @Nullable Integer requestedMaxUtf8Bytes) {
        if (ownerId <= 0) {
            throw ApiError.unauthorized();
        }
        if (mediaId == null || mediaId.isBlank() || mediaId.trim().length() > 64) {
            throw ApiError.missing();
        }
        if (questionText == null || questionText.isBlank()) {
            throw ApiError.bad("question_text is required");
        }
        if (db == null) {
            throw new IllegalStateException("database is required to preview media material excerpts");
        }
        String cleanMediaId = mediaId.trim();
        Integer owned = db.queryForObject(
                "SELECT COUNT(*) FROM pf_media WHERE id=? AND owner_id=? AND status='ACTIVE'",
                Integer.class, cleanMediaId, ownerId);
        if (owned == null || owned != 1) {
            throw ApiError.missing();
        }

        int totalBudget = requestedMaxUtf8Bytes == null || requestedMaxUtf8Bytes <= 0
                ? DEFAULT_MAX_UTF8_BYTES
                : Math.max(MIN_MAX_UTF8_BYTES, Math.min(requestedMaxUtf8Bytes, HARD_MAX_UTF8_BYTES));

        List<Map<String, Object>> selRows = db.queryForList(
                "SELECT revision, materials_json FROM pf_review_selection WHERE media_id=? AND owner_id=?",
                cleanMediaId, ownerId);
        long selectionRevision = 0L;
        List<SelectedMaterialRef> refs = new ArrayList<>();
        if (!selRows.isEmpty()) {
            Map<String, Object> sel = selRows.getFirst();
            selectionRevision = ((Number) sel.get("revision")).longValue();
            refs.addAll(parseSelectionRefs(String.valueOf(sel.get("materials_json"))));
        }

        if (materialIdFilter != null && !materialIdFilter.isBlank()) {
            String filter = materialIdFilter.trim();
            refs = refs.stream().filter(ref -> filter.equals(ref.materialId())).toList();
            if (refs.isEmpty()) {
                throw ApiError.missing();
            }
        }

        List<Map<String, Object>> materialViews = new ArrayList<>();
        int aggregateTotalBytes = 0;
        int aggregateSelectedBytes = 0;
        int remainingBudget = totalBudget;
        int remainingCount = refs.size();

        for (SelectedMaterialRef ref : refs) {
            List<Map<String, Object>> rows = db.queryForList(
                    "SELECT m.name, m.kind, r.extracted_text, r.extracted_sha256 "
                            + "FROM pf_material m "
                            + "JOIN pf_material_revision r ON r.material_id=m.id AND r.revision=? "
                            + "WHERE m.id=? AND m.owner_id=? AND m.status='ACTIVE'",
                    ref.revision(), ref.materialId(), ownerId);
            if (rows.size() != 1 || rows.getFirst().get("extracted_text") == null) {
                throw ApiError.conflict("MATERIAL_SOURCE_STALE");
            }
            Map<String, Object> row = rows.getFirst();
            String text = String.valueOf(row.get("extracted_text"));
            String sha = row.get("extracted_sha256") == null ? ref.sha256() : String.valueOf(row.get("extracted_sha256"));
            int perMaterialBudget = Math.max(MIN_MAX_UTF8_BYTES, remainingBudget / Math.max(1, remainingCount));
            perMaterialBudget = Math.min(perMaterialBudget, Math.max(MIN_MAX_UTF8_BYTES, remainingBudget));
            ExcerptPageResult page = remainingBudget >= MIN_MAX_UTF8_BYTES
                    ? selectExcerptsForQuestion(text, ref.revision(), sha, questionText, perMaterialBudget)
                    : emptyTruncatedPage(text, ref.revision(), sha, 0);

            aggregateTotalBytes += page.totalMaterialUtf8Bytes();
            aggregateSelectedBytes += page.selectedUtf8Bytes();
            remainingBudget = Math.max(0, totalBudget - aggregateSelectedBytes);
            remainingCount--;

            Map<String, Object> item = new LinkedHashMap<>();
            item.put("material_id", ref.materialId());
            item.put("name", row.get("name"));
            item.put("kind", row.get("kind"));
            item.put("material_version", page.materialVersion());
            item.put("material_sha256", page.materialSha256());
            item.put("total_material_chars", page.totalMaterialChars());
            item.put("total_material_utf8_bytes", page.totalMaterialUtf8Bytes());
            item.put("max_utf8_bytes", page.maxUtf8Bytes());
            item.put("selected_utf8_bytes", page.selectedUtf8Bytes());
            item.put("truncated_material_bytes", page.truncatedMaterialBytes());
            item.put("truncated", page.truncated());
            item.put("utf8_budget_utilization", page.utf8BudgetUtilization());
            item.put("total_paragraphs", page.totalParagraphs());
            item.put("excerpts", toExcerptViews(page.excerpts()));
            materialViews.add(item);
        }

        int aggregateTruncatedBytes = Math.max(0, aggregateTotalBytes - aggregateSelectedBytes);
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("media_id", cleanMediaId);
        response.put("selection_revision", selectionRevision);
        response.put("question_text", questionText.strip());
        response.put("max_utf8_bytes", totalBudget);
        response.put("total_material_utf8_bytes", aggregateTotalBytes);
        response.put("total_selected_utf8_bytes", aggregateSelectedBytes);
        response.put("truncated_material_bytes", aggregateTruncatedBytes);
        response.put("truncated", aggregateTruncatedBytes > 0);
        response.put("utf8_budget_utilization", round4((double) aggregateSelectedBytes / totalBudget));
        response.put("dsh_tool_limit_bytes", DSH_TOOL_RESPONSE_LIMIT_BYTES);
        response.put("dsh_limit_ratio", round4((double) aggregateSelectedBytes / DSH_TOOL_RESPONSE_LIMIT_BYTES));
        response.put("materials", materialViews);
        return response;
    }

    private static ExcerptPageResult emptyTruncatedPage(String text, long version, String sha, int budget) {
        int totalBytes = utf8Length(text);
        return new ExcerptPageResult(
                version, sha, text.length(), totalBytes, budget, 0, totalBytes,
                totalBytes > 0, 0.0, 0, List.of());
    }

    private List<SelectedMaterialRef> parseSelectionRefs(String json) {
        try {
            JsonNode arr = mapper.readTree(json);
            if (!arr.isArray()) {
                return List.of();
            }
            List<SelectedMaterialRef> out = new ArrayList<>();
            for (JsonNode item : arr) {
                String id = item.path("material_id").asText("");
                long rev = item.path("revision").asLong(0L);
                String sha = item.path("sha256").asText("");
                if (!id.isBlank() && rev >= 1) {
                    out.add(new SelectedMaterialRef(id, rev, sha));
                }
            }
            return out;
        } catch (Exception ex) {
            throw new IllegalStateException("stored material selection invalid", ex);
        }
    }

    private static List<Map<String, Object>> toExcerptViews(List<MaterialExcerpt> excerpts) {
        List<Map<String, Object>> list = new ArrayList<>(excerpts.size());
        for (MaterialExcerpt ex : excerpts) {
            Map<String, Object> view = new LinkedHashMap<>();
            view.put("paragraph_index", ex.paragraphIndex());
            view.put("section_heading", ex.sectionHeading());
            view.put("char_start", ex.charStart());
            view.put("char_end", ex.charEnd());
            view.put("utf8_bytes", ex.utf8Bytes());
            view.put("relevance_score", ex.relevanceScore());
            view.put("matched_terms", ex.matchedTerms());
            view.put("excerpt_text", ex.excerptText());
            list.add(view);
        }
        return list;
    }

    /**
     * Split source text into offset-exact paragraph chunks (preserving exact {@code charStart}/{@code charEnd}
     * indices into {@code source}), sub-chunking oversized single-block paragraphs so even huge flat
     * documents fit cleanly within the UTF-8 byte budget.
     */
    private static List<ParagraphSpan> segmentParagraphs(String source) {
        List<ParagraphSpan> spans = new ArrayList<>();
        String currentHeading = null;
        int len = source.length();
        int idx = 0;
        int paraIndex = 0;

        while (idx < len) {
            while (idx < len && (source.charAt(idx) == '\n' || source.charAt(idx) == '\r')) {
                idx++;
            }
            if (idx >= len) break;

            int blockStart = idx;
            int blockEnd = findParagraphEnd(source, blockStart);
            int trimmedStart = trimLeadingHorizontalWhitespace(source, blockStart, blockEnd);
            int trimmedEnd = trimTrailingWhitespace(source, trimmedStart, blockEnd);
            idx = blockEnd;

            if (trimmedStart >= trimmedEnd) {
                continue;
            }
            String blockText = source.substring(trimmedStart, trimmedEnd);
            String firstLine = firstLineOf(blockText);
            if (HEADING_LINE.matcher(firstLine).matches()) {
                currentHeading = firstLine.length() > 80 ? firstLine.substring(0, 80) : firstLine;
            }

            if (utf8Length(blockText) <= MAX_PARAGRAPH_UTF8_BYTES) {
                spans.add(new ParagraphSpan(paraIndex++, currentHeading, trimmedStart, trimmedEnd));
            } else {
                int subStart = trimmedStart;
                while (subStart < trimmedEnd) {
                    subStart = trimLeadingHorizontalWhitespace(source, subStart, trimmedEnd);
                    if (subStart >= trimmedEnd) break;
                    int hardEnd = fitUtf8EndOffset(source, subStart, trimmedEnd, MAX_PARAGRAPH_UTF8_BYTES);
                    int chosenEnd = findNaturalBreak(source, subStart, hardEnd, trimmedEnd);
                    if (chosenEnd <= subStart) {
                        chosenEnd = Math.max(subStart + 1, hardEnd);
                    }
                    int cleanEnd = trimTrailingWhitespace(source, subStart, chosenEnd);
                    if (cleanEnd > subStart) {
                        spans.add(new ParagraphSpan(paraIndex++, currentHeading, subStart, cleanEnd));
                    }
                    subStart = chosenEnd;
                }
            }
        }
        return spans;
    }

    private static int findParagraphEnd(String source, int start) {
        int len = source.length();
        int i = start;
        while (i < len) {
            char ch = source.charAt(i);
            if (ch == '\n' || ch == '\r') {
                int lineBreakEnd = i + 1;
                if (ch == '\r' && lineBreakEnd < len && source.charAt(lineBreakEnd) == '\n') {
                    lineBreakEnd++;
                }
                int scan = lineBreakEnd;
                while (scan < len && (source.charAt(scan) == ' ' || source.charAt(scan) == '\t')) {
                    scan++;
                }
                if (scan >= len || source.charAt(scan) == '\n' || source.charAt(scan) == '\r') {
                    return i;
                }
                // Also start a new block on Markdown heading lines even without blank lines.
                int nextLineEnd = scan;
                while (nextLineEnd < len && source.charAt(nextLineEnd) != '\n' && source.charAt(nextLineEnd) != '\r') {
                    nextLineEnd++;
                }
                String nextLine = source.substring(scan, nextLineEnd).trim();
                if (HEADING_LINE.matcher(nextLine).matches()) {
                    return i;
                }
                i = lineBreakEnd;
            } else {
                i++;
            }
        }
        return len;
    }

    private static int findNaturalBreak(String source, int start, int hardEnd, int blockEnd) {
        if (hardEnd >= blockEnd) {
            return blockEnd;
        }
        int minBreak = start + (hardEnd - start) / 2;
        for (int i = hardEnd - 1; i >= minBreak; i--) {
            char ch = source.charAt(i);
            if (ch == '。' || ch == '！' || ch == '？' || ch == '!' || ch == '?' || ch == '；' || ch == ';' || ch == '\n') {
                return i + 1;
            }
        }
        return hardEnd;
    }

    private static int fitUtf8EndOffset(String text, int start, int limitEnd, int maxBytes) {
        int bytes = 0;
        int pos = start;
        while (pos < limitEnd) {
            int cp = text.codePointAt(pos);
            int charCount = Character.charCount(cp);
            int cpBytes = utf8BytesForCodePoint(cp);
            if (bytes + cpBytes > maxBytes) {
                break;
            }
            bytes += cpBytes;
            pos += charCount;
        }
        return pos;
    }

    private static int utf8BytesForCodePoint(int cp) {
        if (cp <= 0x7F) return 1;
        if (cp <= 0x7FF) return 2;
        if (cp <= 0xFFFF) return 3;
        return 4;
    }

    private static int utf8Length(String text) {
        return text.getBytes(StandardCharsets.UTF_8).length;
    }

    private static int trimLeadingHorizontalWhitespace(String text, int start, int end) {
        int i = start;
        while (i < end && Character.isWhitespace(text.charAt(i))) {
            i++;
        }
        return i;
    }

    private static int trimTrailingWhitespace(String text, int start, int end) {
        int i = end;
        while (i > start && Character.isWhitespace(text.charAt(i - 1))) {
            i--;
        }
        return i;
    }

    private static String firstLineOf(String block) {
        int nl = block.indexOf('\n');
        int cr = block.indexOf('\r');
        int cut = block.length();
        if (nl >= 0) cut = Math.min(cut, nl);
        if (cr >= 0) cut = Math.min(cut, cr);
        return block.substring(0, cut).trim();
    }

    private static List<QueryTerm> extractQueryTerms(@Nullable String questionText) {
        String norm = Normalizer.normalize(questionText == null ? "" : questionText, Normalizer.Form.NFKC)
                .toLowerCase(Locale.ROOT);
        Map<String, Double> terms = new LinkedHashMap<>();

        Matcher ascii = ASCII_TERM.matcher(norm);
        while (ascii.find()) {
            String token = ascii.group();
            terms.put(token, 2.5);
        }

        Matcher cjk = CJK_RUN.matcher(norm);
        while (cjk.find()) {
            String run = cjk.group();
            int[] cp = run.codePoints().toArray();
            if (cp.length == 1) {
                terms.putIfAbsent(run, 0.8);
                continue;
            }
            for (int i = 0; i + 2 <= cp.length; i++) {
                String bigram = new String(cp, i, 2);
                if (!ZH_STOP_BIGRAMS.contains(bigram)) {
                    terms.putIfAbsent(bigram, 1.0);
                }
            }
            for (int i = 0; i + 3 <= cp.length && terms.size() < 80; i++) {
                String trigram = new String(cp, i, 3);
                terms.putIfAbsent(trigram, 1.4);
            }
        }

        List<QueryTerm> result = new ArrayList<>(terms.size());
        for (Map.Entry<String, Double> e : terms.entrySet()) {
            result.add(new QueryTerm(e.getKey(), e.getValue()));
        }
        return result;
    }

    private static ScoreDetail scoreParagraph(String slice, @Nullable String heading, List<QueryTerm> queryTerms) {
        if (queryTerms.isEmpty()) {
            return new ScoreDetail(0.0, List.of());
        }
        String normBody = Normalizer.normalize(slice, Normalizer.Form.NFKC).toLowerCase(Locale.ROOT);
        String normHeading = heading == null
                ? ""
                : Normalizer.normalize(heading, Normalizer.Form.NFKC).toLowerCase(Locale.ROOT);

        double score = 0.0;
        Set<String> matched = new LinkedHashSet<>();
        for (QueryTerm term : queryTerms) {
            int count = countOccurrences(normBody, term.term());
            boolean inHeading = !normHeading.isEmpty() && normHeading.contains(term.term());
            if (count > 0 || inHeading) {
                matched.add(term.term());
                if (count > 0) {
                    score += term.weight() * (1.0 + 0.35 * Math.log(count));
                }
                if (inHeading) {
                    score += term.weight() * 0.8;
                }
            }
        }
        if (score > 0.0) {
            // Mild length normalization so concise high-density paragraphs rank above sprawling noise.
            double lenNorm = 1.0 + 0.15 * Math.log(1.0 + slice.length() / 200.0);
            score = score / lenNorm;
        }
        return new ScoreDetail(score, List.copyOf(matched));
    }

    private static int countOccurrences(String haystack, String needle) {
        int count = 0;
        int from = 0;
        while (from <= haystack.length() - needle.length()) {
            int pos = haystack.indexOf(needle, from);
            if (pos < 0) break;
            count++;
            from = pos + needle.length();
            if (count >= 16) break;
        }
        return count;
    }

    private static double round4(double value) {
        return Math.round(value * 10_000.0) / 10_000.0;
    }

    private record SelectedMaterialRef(String materialId, long revision, String sha256) {}

    private record ParagraphSpan(int paragraphIndex, @Nullable String sectionHeading, int charStart, int charEnd) {}

    private record QueryTerm(String term, double weight) {}

    private record ScoreDetail(double score, List<String> matchedTerms) {}

    private record ScoredParagraph(
            ParagraphSpan span,
            String text,
            int utf8Bytes,
            double score,
            List<String> matchedTerms) {}
}
