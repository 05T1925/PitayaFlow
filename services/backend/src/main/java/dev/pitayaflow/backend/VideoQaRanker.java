package dev.pitayaflow.backend;

import dev.pitayaflow.backend.evidence.VideoQaVocabulary;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.Set;
import java.util.regex.Pattern;

/** In-attempt lexical ranking of already scope-checked, time-ordered evidence. */
final class VideoQaRanker {
    private static final Pattern WORD = Pattern.compile("[\\p{IsHan}]+|[\\p{L}\\p{N}&&[^\\p{IsHan}]]+");
    private static final Set<String> FUNCTION_WORDS = Set.of(
            "什么", "哪些", "哪个", "如何", "为什么", "为何", "怎么", "怎样", "是否", "多少", "具体", "这里",
            "课上", "讲了", "这个", "那个", "这段", "请问", "一下", "有没", "没有", "为什", "么样",
            "is", "are", "on", "or", "by", "of", "to", "the", "and", "for", "in", "how", "what", "why", "which",
            "where", "when", "with", "does", "this", "that", "you", "can", "about", "please", "explain");
    private static final Pattern OVERVIEW = Pattern.compile(
            "(?:请|帮我)?(?:概括|总结|介绍|梳理)(?:一下)?(?:本|这|全|整个|这里|刚才|当前)?(?:段|个|节|门|堂|部)?(?:视频|音频|课|课程|演讲)?(?:的)?(?:内容|重点|主题|要点)?"
                    + "|(?:这|本)(?:个|节|门)?(?:视频|音频|课|课程|演讲)(?:主要)?讲了什么"
                    + "|(?:summarize|summarise)(?: (?:this|the) (?:video|talk|course))?");
    private static final Pattern HAN = Pattern.compile("\\p{IsHan}");
    private static final Pattern NAME = Pattern.compile("[A-Z][a-zA-Z0-9]{1,}");
    private static final Pattern ATTRIBUTE = Pattern.compile("([\\p{IsHan}]{2,12})的([\\p{IsHan}]{2,12}?)(?:是什|怎么|如何|是怎|是否|有什|是多)");
    private static final Pattern COUNT = Pattern.compile("(?:需要|至少|最多|最少|至多|超过|不得多于|不超过|要求|必须有|要)几(台|个|张|块|次|条|件|天|年|月|分钟|秒|倍|人|份|套|层)");
    private static final Pattern NUMBER = Pattern.compile("[0-9零一二两三四五六七八九十百千万亿]\\s*(台|个|张|块|次|条|件|天|年|月|分钟|秒|倍|人|份|套|层)");
    private static final Pattern COST = Pattern.compile("多少钱|多少元|多少美元|售价多少|价格是多少");
    private static final Pattern MONEY = Pattern.compile("[¥￥$€£]\\s*\\d|[0-9零一二两三四五六七八九十百千万亿]\\s*(?:元|美元|欧元|英镑|分/|块钱|usd|eur)|免费");
    private static final Comparator<Hit> BEST_FIRST = Comparator.comparingDouble(Hit::score).reversed()
            .thenComparingInt(Hit::position);

    private VideoQaRanker() {}

    static boolean overview(String text) {
        return OVERVIEW.matcher(VideoSearchService.normalize(text).strip().replaceFirst("[?。!]+$", "")).matches();
    }
    static boolean crossScript(String text, List<Map<String, Object>> units) {
        if (!VideoSearchService.literalTokens(text).isEmpty() || units.isEmpty()) return false;
        boolean han = HAN.matcher(text).find();
        return units.stream().allMatch(row -> HAN.matcher((String) row.get("text")).find() != han);
    }

    private record Hit(int position, double score) {}

    /**
     * A 64-bit mask per cue instead of a full-text inverted index per request. With no hits the tool
     * can still request a reformulation. The public search endpoint keeps its own literal LIKE rules.
     */
    static List<Long> rank(List<Map<String, Object>> units, String query, int limit) {
        if (units.isEmpty() || VideoSearchService.meaningfulLength(query) < 2) return List.of();
        String normalized = VideoSearchService.normalize(query);
        var literals = VideoSearchService.literalTokens(query);
        Set<String> terms = new LinkedHashSet<>();
        for (String literal : literals) terms.add(literal);
        var words = WORD.matcher(normalized);
        while (words.find() && terms.size() < Long.SIZE) {
            String token = words.group();
            if (isHan(token)) {
                for (String gram : VideoSearchService.questionGrams(token)) {
                    if (!FUNCTION_WORDS.contains(gram)) terms.add(gram);
                    if (terms.size() == Long.SIZE) break;
                }
            } else if (token.length() > 1 && !FUNCTION_WORDS.contains(token)) {
                terms.add(token);
            }
        }
        if (terms.isEmpty()) return List.of();
        var keys = List.copyOf(terms);
        var aliases = keys.stream().map(key -> VideoQaVocabulary.aliases(key, query)).toList();
        var hints = literals.isEmpty() ? VideoQaVocabulary.translations(normalized) : List.<VideoQaVocabulary.Hint>of();
        var translated = new long[units.size()];
        int[] conceptFrequency = new int[hints.size()];
        long specific = 0;
        for (int n = 0; n < hints.size(); n++) {
            if (hints.get(n).specific()) specific |= 1L << n;
        }
        boolean hanQuery = HAN.matcher(normalized).find();
        long[] masks = new long[units.size()];
        int[] frequency = new int[keys.size()];
        long available = 0;
        int hanRows = 0;
        for (int i = 0; i < units.size(); i++) {
            String text = VideoSearchService.normalize((String) units.get(i).get("text"));
            boolean hanRow = HAN.matcher(text).find();
            if (hanRow) hanRows++;
            if (!literals.isEmpty() && !literals.stream().allMatch(text::contains)) continue;
            for (int term = 0; term < keys.size(); term++) {
                String key = keys.get(term);
                if (term < literals.size() || VideoQaVocabulary.contains(text, key)
                        || matchesAlias(text, aliases.get(term))) {
                    masks[i] |= 1L << term;
                    frequency[term]++;
                }
            }
            if (hanRow != hanQuery) {
                for (int n = 0; n < hints.size(); n++) {
                    if (hints.get(n).appearsIn(text)) {
                        translated[i] |= 1L << n;
                        conceptFrequency[n]++;
                    }
                }
            }
            available |= masks[i];
        }
        if (available == 0 && hints.isEmpty()) return List.of();
        double[] translatedWeights = new double[hints.size()];
        for (int i = 0; i < hints.size(); i++) {
            translatedWeights[i] = Math.log((units.size() + 1d) / (conceptFrequency[i] + 0.5d));
        }

        // Keep product identifiers intact. "Go" must not hit "Google", even in a mixed-script ASR cue.
        long identifiers = 0;
        double[] weights = new double[keys.size()];
        for (int term = 0; term < keys.size(); term++) {
            String key = keys.get(term);
            if (!isHan(key) && Character.isLetter(key.codePointAt(0))) identifiers |= 1L << term;
            // BM25's smoothed inverse document frequency, binary term frequency per cue.
            weights[term] = Math.log((units.size() + 1d) / (frequency[term] + 0.5d));
        }
        boolean mixed = identifiers != 0 && hanQuery;
        if (mixed && (identifiers & available) == 0) return List.of();
        // Same-language questions about a named product or X's Y need that subject, not just
        // the category. Do not require every literal identifier in translated/foreign subtitles.
        long subject = 0;
        long attribute = 0;
        boolean predominantlyHan = hanRows * 2 >= units.size();
        if (mixed && predominantlyHan || !hanQuery && !hints.isEmpty()) {
            long required = 0;
            var names = NAME.matcher(query);
            while (names.find()) {
                String key = VideoSearchService.normalize(names.group());
                int index = keys.indexOf(key);
                if (index >= 0 && (mixed || VideoQaVocabulary.namedSubject(key))) required |= 1L << index;
            }
            if ((available & required) != required) return List.of();
        }
        if (predominantlyHan) {
            var relation = ATTRIBUTE.matcher(normalized);
            if (relation.find()) {
                subject = termsIn(keys, relation.group(1));
                attribute = termsIn(keys, relation.group(2));
            }
        }
        var count = COUNT.matcher(normalized);
        String classifier = count.find() ? count.group(1) : null;
        boolean cost = COST.matcher(normalized).find();
        var best = new PriorityQueue<Hit>(limit, BEST_FIRST.reversed());
        for (int i = 0; i < masks.length; i++) {
            long mask = masks[i];
            if (mask == 0 && translated[i] == 0) continue;
            long neighbours = (i > 0 ? masks[i - 1] : 0) | (i + 1 < masks.length ? masks[i + 1] : 0);
            long local = mask | neighbours;
            if (mixed && (local & identifiers) == 0) continue;
            long nearby = (i > 0 ? translated[i - 1] : 0)
                    | (i + 1 < translated.length ? translated[i + 1] : 0);
            // A lone generic translation ("storage", "request", ...) cannot create a hit.
            // Require a technical phrase, a second concept, or a nearby literal anchor.
            if (mask == 0 && local == 0 && (translated[i] & specific) == 0
                    && Long.bitCount(nearby | translated[i]) < 2) {
                continue;
            }
            // A multi-part question can be supported by several hits. For "X 的 Y" the
            // two ideas must occur together. A single common bigram cannot stand for a long Y.
            if (subject != 0 && attribute != 0 && ((local & subject) == 0
                    || Long.bitCount(local & attribute) * 2 < Long.bitCount(attribute))) {
                continue;
            }
            if ((cost || classifier != null) && !quantityNearby(units, i, cost, classifier)) continue;
            double score = sum(weights, mask) + 0.35 * sum(weights, neighbours & ~mask)
                    + 0.75 * (sum(translatedWeights, translated[i]) + 0.35 * sum(translatedWeights, nearby & ~translated[i]));
            var hit = new Hit(i, score);
            if (best.size() == limit && BEST_FIRST.compare(hit, best.element()) >= 0) continue;
            if (best.size() == limit) best.remove();
            best.add(hit);
        }
        return best.stream().sorted(BEST_FIRST)
                .map(hit -> VideoQaDraft.segmentId((String) units.get(hit.position()).get("id")).orElseThrow()).toList();
    }

    private static long termsIn(List<String> keys, String phrase) {
        long mask = 0;
        for (int i = 0; i < keys.size(); i++) {
            if (phrase.contains(keys.get(i))) mask |= 1L << i;
        }
        return mask;
    }

    private static boolean isHan(String key) {
        return Character.UnicodeScript.of(key.codePointAt(0)) == Character.UnicodeScript.HAN;
    }

    private static boolean matchesAlias(String text, List<String> aliases) {
        for (String alias : aliases) {
            if (VideoQaVocabulary.contains(text, alias)) return true;
        }
        return false;
    }

    private static double sum(double[] weights, long mask) {
        double score = 0;
        for (long bits = mask; bits != 0; bits &= bits - 1) score += weights[Long.numberOfTrailingZeros(bits)];
        return score;
    }

    private static boolean quantityNearby(List<Map<String, Object>> units, int at, boolean cost, String classifier) {
        for (int i = Math.max(0, at - 1); i <= Math.min(at + 1, units.size() - 1); i++) {
            String text = VideoSearchService.normalize((String) units.get(i).get("text"));
            if (cost) {
                if (MONEY.matcher(text).find()) return true;
            } else {
                var numbers = NUMBER.matcher(text);
                while (numbers.find()) {
                    if (classifier.equals(numbers.group(1))) return true;
                }
            }
        }
        return false;
    }
}
