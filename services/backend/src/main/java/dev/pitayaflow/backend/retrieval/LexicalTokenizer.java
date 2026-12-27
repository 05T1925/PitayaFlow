package dev.pitayaflow.backend.retrieval;

import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.lang.Nullable;

/**
 * Shared deterministic lexical tokenizer and Okapi BM25 scorer across global search,
 * interview-gap course retrieval, and private-transcript companion retrieval.
 *
 * <p>Preserves domain-specific technical symbols attached to identifiers (such as {@code C++},
 * {@code B+}, {@code C#}) while stripping MySQL Boolean Mode operators before SQL execution and
 * removing high-frequency Chinese/English query filler stopwords.
 */
public final class LexicalTokenizer {
    private static final double BM25_K1 = 1.5;
    private static final double BM25_B = 0.75;

    private static final Pattern QUERY_TOKEN = Pattern.compile(
            "[a-z][a-z0-9]*(?:\\+\\+|\\+|#)|[a-z0-9][a-z0-9_.-]{1,31}|[\\p{IsHan}]{2,16}");
    private static final Pattern ASCII_TERM = Pattern.compile(
            "[a-z][a-z0-9]*(?:\\+\\+|\\+|#)|[a-z0-9][a-z0-9_.-]{1,31}");
    private static final Pattern CJK_RUN = Pattern.compile("[\\p{IsHan}]+");
    private static final Pattern MYSQL_BOOLEAN_OP = Pattern.compile("[+\\-<>()~*\"@]");

    private static final Set<String> STOP_ASCII = Set.of(
            "the", "and", "for", "with", "from", "this", "that", "what", "how", "why",
            "please", "about", "into", "your", "have", "does", "when", "where", "which");

    private static final Set<String> STOP_CJK = Set.of(
            "什么", "怎么", "如何", "为什", "为什么", "请问", "一下", "讲讲", "介绍",
            "问题", "具体", "情况", "进行", "方式", "过程", "方面", "相关", "可以",
            "没有", "缺少", "补充", "需要", "以及", "或者", "这个", "那个", "一下吧",
            "怎么回事", "什么是", "告诉我", "帮我", "能否", "一下吗");

    private LexicalTokenizer() {}

    /** Extracts deduplicated technical ASCII tokens and CJK phrases with stopwords filtered. */
    public static List<String> extractQueryTokens(@Nullable String raw, int maxTokens) {
        String norm = normalize(raw);
        if (norm.isEmpty() || maxTokens <= 0) {
            return List.of();
        }
        LinkedHashSet<String> tokens = new LinkedHashSet<>();
        Matcher matcher = QUERY_TOKEN.matcher(norm);
        while (matcher.find() && tokens.size() < maxTokens) {
            String tok = matcher.group().trim();
            if (tok.length() < 2 || STOP_ASCII.contains(tok) || STOP_CJK.contains(tok)) {
                continue;
            }
            tokens.add(tok);
        }
        return List.copyOf(tokens);
    }

    /**
     * Extracts technical terms (preserving {@code c++}, {@code b+}, {@code c#}) plus sliding CJK
     * bigrams for deterministic lexical matching and BM25 re-ranking.
     */
    public static List<String> extractBigramsAndTerms(@Nullable String raw, int maxTerms) {
        String norm = normalize(raw);
        if (norm.isEmpty() || maxTerms <= 0) {
            return List.of();
        }
        LinkedHashSet<String> terms = new LinkedHashSet<>();
        Matcher ascii = ASCII_TERM.matcher(norm);
        while (ascii.find() && terms.size() < maxTerms) {
            String term = ascii.group();
            if (!STOP_ASCII.contains(term)) {
                terms.add(term);
            }
        }
        Matcher cjk = CJK_RUN.matcher(norm);
        while (cjk.find() && terms.size() < maxTerms) {
            String run = cjk.group();
            if (run.length() == 2) {
                if (!STOP_CJK.contains(run)) {
                    terms.add(run);
                }
            } else {
                for (int i = 0; i + 1 < run.length() && terms.size() < maxTerms; i++) {
                    String bigram = run.substring(i, i + 2);
                    if (!STOP_CJK.contains(bigram)) {
                        terms.add(bigram);
                    }
                }
            }
        }
        return List.copyOf(terms);
    }

    /**
     * Builds a safe MySQL Boolean Mode FULLTEXT query string.
     *
     * <p>For 1–2 tokens, all tokens are mandatory ({@code +token}). For 3+ tokens (long natural
     * language questions), only the 2 most discriminative tokens carry {@code +} while remaining
     * tokens act as optional relevance boosters, eliminating all-mandatory zero-hit regressions.
     */
    public static String toBooleanFulltextQuery(@Nullable String raw) {
        List<String> extracted = extractQueryTokens(raw, 8);
        LinkedHashSet<String> safe = new LinkedHashSet<>();
        for (String token : extracted) {
            String sanitized = sanitizeForMysqlBoolean(token);
            if (sanitized.length() >= 2) {
                safe.add(sanitized);
            }
        }
        if (safe.isEmpty()) {
            return "";
        }
        List<String> ordered = new ArrayList<>(safe);
        if (ordered.size() <= 3) {
            List<String> clauses = new ArrayList<>(ordered.size());
            for (String tok : ordered) {
                clauses.add("+" + tok);
            }
            return String.join(" ", clauses);
        }
        Set<String> mandatory = selectTopDiscriminative(ordered, 2);
        List<String> clauses = new ArrayList<>(ordered.size());
        for (String tok : ordered) {
            clauses.add(mandatory.contains(tok) ? "+" + tok : tok);
        }
        return String.join(" ", clauses);
    }

    /**
     * Builds an all-optional, operator-escaped MySQL Boolean Mode query (suitable for recall-first
     * multi-term gap/transcript expansion).
     */
    public static String toOptionalBooleanQuery(List<String> terms, int maxTerms) {
        if (terms == null || terms.isEmpty() || maxTerms <= 0) {
            return "";
        }
        LinkedHashSet<String> safe = new LinkedHashSet<>();
        for (String term : terms) {
            if (safe.size() >= maxTerms) {
                break;
            }
            String sanitized = sanitizeForMysqlBoolean(term);
            if (sanitized.length() >= 2) {
                safe.add(sanitized);
            }
        }
        return String.join(" ", safe);
    }

    /** Strips MySQL Boolean Mode metacharacters so user input can never trigger SQL syntax errors. */
    public static String sanitizeForMysqlBoolean(@Nullable String token) {
        if (token == null || token.isBlank()) {
            return "";
        }
        return MYSQL_BOOLEAN_OP.matcher(token).replaceAll("").trim();
    }

    /** Computes corpus document frequencies across candidate texts for Okapi BM25 ranking. */
    public static Map<String, Integer> documentFrequencies(List<String> queryTerms, List<String> documents) {
        Map<String, Integer> df = new HashMap<>();
        if (queryTerms == null || documents == null) {
            return df;
        }
        for (String doc : documents) {
            String lower = normalize(doc);
            for (String term : queryTerms) {
                if (!term.isEmpty() && lower.contains(term)) {
                    df.merge(term, 1, Integer::sum);
                }
            }
        }
        return df;
    }

    /** Computes deterministic Okapi BM25 score for a single document against normalized query terms. */
    public static double bm25Score(
            List<String> queryTerms,
            String document,
            Map<String, Integer> docFreq,
            int totalDocs,
            double avgDocLen) {
        if (queryTerms == null || queryTerms.isEmpty() || document == null || document.isBlank()) {
            return 0.0;
        }
        String lower = normalize(document);
        double docLen = Math.max(1.0, lower.length());
        double meanLen = Math.max(1.0, avgDocLen);
        int n = Math.max(1, totalDocs);
        double score = 0.0;
        for (String term : queryTerms) {
            if (term.isEmpty()) {
                continue;
            }
            int tf = countOccurrences(lower, term);
            if (tf <= 0) {
                continue;
            }
            int df = Math.max(1, docFreq.getOrDefault(term, 1));
            double idf = Math.log(1.0 + (n - df + 0.5) / (df + 0.5));
            double tfNorm = (tf * (BM25_K1 + 1.0)) / (tf + BM25_K1 * (1.0 - BM25_B + BM25_B * (docLen / meanLen)));
            double domainBoost = term.length() >= 3 ? 1.15 : 1.0;
            score += idf * tfNorm * domainBoost;
        }
        return score;
    }

    private static Set<String> selectTopDiscriminative(List<String> tokens, int count) {
        record Ranked(String token, int index, double weight) {}
        List<Ranked> ranked = new ArrayList<>(tokens.size());
        for (int i = 0; i < tokens.size(); i++) {
            String tok = tokens.get(i);
            boolean ascii = tok.chars().allMatch(c -> c < 128);
            double weight = Math.min(tok.length(), 10) + (ascii ? 1.5 : 0.0);
            ranked.add(new Ranked(tok, i, weight));
        }
        ranked.sort(Comparator.comparingDouble(Ranked::weight).reversed().thenComparingInt(Ranked::index));
        LinkedHashSet<String> top = new LinkedHashSet<>();
        for (int i = 0; i < Math.min(count, ranked.size()); i++) {
            top.add(ranked.get(i).token());
        }
        return top;
    }

    private static int countOccurrences(String haystack, String needle) {
        int count = 0;
        int idx = 0;
        while ((idx = haystack.indexOf(needle, idx)) >= 0) {
            count++;
            idx += needle.length();
        }
        return count;
    }

    private static String normalize(@Nullable String raw) {
        if (raw == null || raw.isBlank()) {
            return "";
        }
        return Normalizer.normalize(raw, Normalizer.Form.NFKC).toLowerCase(Locale.ROOT).trim();
    }
}
