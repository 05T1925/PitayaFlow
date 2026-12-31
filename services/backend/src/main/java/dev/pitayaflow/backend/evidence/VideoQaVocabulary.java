package dev.pitayaflow.backend.evidence;

import java.text.Normalizer;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;
import java.util.regex.Pattern;

/**
 * Closed, bidirectional technical vocabulary. Only literal word or phrase boundaries count.
 * These hints are not evidence. Citation checks always see the original cue, never a translation.
 */
public final class VideoQaVocabulary {
    private VideoQaVocabulary() {}
    private static final int MAX_HINTS = 12;
    private static final Pattern HAN = Pattern.compile("\\p{IsHan}");
    private static final Pattern WORD = Pattern.compile("(?<![A-Za-z0-9])[A-Za-z][a-zA-Z0-9]{1,31}(?![A-Za-z0-9])");
    private static final Pattern SUBJECT_PREFIX = Pattern.compile("(?i)(?:^|\\s)(?:does|did|about|using)\\s+$");
    private static final Pattern COMPARISON = Pattern.compile("(?i)比较|对比|分别|区别|\\b(?:compare|versus|vs)\\b");
    private static final Set<String> UNITS = Set.of("gb", "mb", "kb", "tb", "ms", "qps", "tps", "ops", "rps", "mbps",
            "mhz", "ghz", "khz", "hz", "mib", "gib", "kib");

    private static final Set<String> OPENERS = Set.of("what", "where", "which", "why", "when", "how", "does",
            "do", "can", "is", "are", "the", "please", "explain", "summarize", "this", "that",
            "show", "tell", "describe", "compare", "list", "give", "discuss", "should", "would");
    private static final Set<String> QUESTION_WORDS = Set.of("summarise", "could", "did", "use", "using",
            "consider", "find", "help", "name", "it", "you",
            "they", "was", "in", "on", "of", "for", "with", "to", "by", "an", "or", "and", "vs", "versus",
            "about", "here", "there", "run", "define", "provide", "briefly", "outline", "walk", "write", "read");
    private static final Map<String, List<String>> ALIASES = Map.ofEntries(
            Map.entry("api", List.of("application programming interface")),
            Map.entry("html", List.of("hypertext markup language")),
            Map.entry("sdk", List.of("software development kit")),
            Map.entry("sql", List.of("structured query language")),
            Map.entry("http", List.of("hypertext transfer protocol")),
            Map.entry("kubernetes", List.of("k8s")),
            Map.entry("postgresql", List.of("postgres")),
            Map.entry("javascript", List.of("js")),
            Map.entry("jvm", List.of("java virtual machine")),
            Map.entry("gc", List.of("garbage collection", "garbage collector")),
            Map.entry("cpu", List.of("central processing unit")),
            Map.entry("gpu", List.of("graphics processing unit")),
            Map.entry("oom", List.of("out of memory", "out-of-memory")),
            Map.entry("llm", List.of("large language model", "large language models")),
            Map.entry("tcp", List.of("transmission control protocol")),
            Map.entry("dns", List.of("domain name system")),
            Map.entry("tls", List.of("transport layer security")));

    private enum Role { PHRASE, TERM, CONTEXT }
    private record Concept(String zh, List<String> en, Role role) {}
    private static Concept context(String zh, String... en) {
        return new Concept(zh, List.of(en), Role.CONTEXT);
    }
    private static Concept term(String zh, String... en) {
        return new Concept(zh, List.of(en), Role.TERM);
    }
    private static Concept phrase(String zh, String... en) {
        return new Concept(zh, List.of(en), Role.PHRASE);
    }
    private static final List<Concept> CONCEPTS = List.of(
            phrase("垃圾回收", "garbage collection", "garbage collector", "gc"),
            phrase("虚拟内存", "virtual memory"), phrase("地址空间", "address space"),
            phrase("内存泄漏", "memory leak", "memory leaks"), phrase("内存分配", "memory allocation"),
            phrase("堆内存", "heap memory"), phrase("线程池", "thread pool"),
            phrase("负载均衡", "load balancing", "load balancer"), phrase("消息队列", "message queue", "message queues"),
            phrase("对象存储", "object storage", "object store"), phrase("存储引擎", "storage engine"),
            phrase("哈希表", "hash table", "hash tables", "hashtable"),
            phrase("查询计划", "query plan", "query plans"), phrase("执行计划", "execution plan"),
            phrase("机器学习", "machine learning"), phrase("语言模型", "language model", "language models"),
            phrase("计算机视觉", "computer vision"), phrase("向量数据库", "vector database", "vector databases"),
            phrase("服务发现", "service discovery"), phrase("依赖注入", "dependency injection"),
            phrase("版本控制", "version control"), phrase("开源软件", "open source software"),
            phrase("分布式系统", "distributed system", "distributed systems"),
            term("数据库", "database", "databases"), term("事务", "transaction", "transactions"),
            term("查询", "query", "queries"), term("索引", "index", "indexes", "indices"),
            term("服务器", "server", "servers"), term("客户端", "client", "clients"),
            term("存储", "storage"), term("内存", "memory"), context("分配", "allocation", "allocate"),
            term("时钟", "clock", "clocks"), context("调度", "schedule", "schedules", "scheduling"),
            term("线程", "thread", "threads"), term("进程", "process", "processes"),
            term("延迟", "latency"), term("吞吐量", "throughput"), context("性能", "performance"),
            context("并发", "concurrency", "concurrent"), context("并行", "parallelism", "parallel"),
            context("分布式", "distributed"), term("副本", "replica", "replicas"),
            context("复制", "replication", "replicate"), term("集群", "cluster", "clusters"),
            term("节点", "node", "nodes"), term("故障", "failure", "failures"),
            term("重试", "retry", "retries"), term("超时", "timeout", "timeouts"),
            term("请求", "request", "requests"), term("响应", "response", "responses"),
            term("浏览器", "browser", "browsers"), term("网络", "network", "networks"),
            context("资源", "resource", "resources"), term("缓存", "cache", "cached", "caching"),
            term("镜像", "image", "images"), term("容器", "container", "containers"),
            term("向量", "vector", "vectors"), term("距离", "distance", "distances"),
            term("相似度", "similarity"), term("维度", "dimension", "dimensions"),
            context("训练", "training", "train"), term("推理", "inference"),
            context("开源", "open source", "open-source"), term("编译器", "compiler", "compilers"),
            term("软件", "software"), term("源码", "source code"), term("代码", "code"),
            context("视频", "video", "videos"), term("音频", "audio"), term("字幕", "subtitles", "captions"),
            term("编码", "encoding", "encode"), term("解码", "decode", "decoding"));

    public record Hint(List<String> alternatives, boolean specific, boolean required) {
        public boolean appearsIn(String normalized) {
            for (String term : alternatives) {
                if (contains(normalized, term)) return true;
            }
            return false;
        }
    }

    /** Expand in only one direction. A query containing both spellings gets no double credit. */
    public static List<Hint> translations(String normalized) {
        return translations(normalized, false);
    }

    static List<Hint> assertions(String normalized) {
        return translations(normalized, true);
    }

    private static List<Hint> translations(String normalized, boolean claim) {
        boolean fromHan = HAN.matcher(normalized).find();
        var result = new ArrayList<Hint>();
        // The phrase entries come first. During verification only, exclude their spans from
        // the component terms, so "对象存储" needs "object store" but no second "storage".
        String remainder = normalized;
        for (var concept : CONCEPTS) {
            boolean phrase = concept.role == Role.PHRASE;
            String text = phrase ? normalized : remainder;
            boolean hanMatch = text.contains(concept.zh);
            if (fromHan && !hanMatch) continue;
            boolean englishMatch = false;
            for (String token : concept.en) {
                if (contains(text, token)) {
                    englishMatch = true;
                    if (claim && phrase && !fromHan) {
                        remainder = remainder.replace(token, " ");
                    } else {
                        break;
                    }
                }
            }
            if (!hanMatch && !englishMatch) continue;
            if (!claim && hanMatch && englishMatch) continue;
            if (claim && phrase && fromHan) remainder = remainder.replace(concept.zh, " ");
            result.add(new Hint(fromHan ? concept.en : List.of(concept.zh), phrase, concept.role != Role.CONTEXT));
            if (!claim && result.size() == MAX_HINTS) break;
        }
        return result;
    }

    /** Only explicit aliases or letter-by-letter spellings of an actual uppercase token. */
    public static List<String> aliases(String key, String original) {
        if (key.length() < 2 || key.charAt(0) < 'a' || key.charAt(0) > 'z') return List.of();
        List<String> values = new ArrayList<>();
        for (var entry : ALIASES.entrySet()) {
            if (entry.getKey().equals(key)) values.addAll(entry.getValue());
            if (entry.getValue().contains(key)) values.add(entry.getKey());
        }
        if ((key.length() >= 3 || ALIASES.containsKey(key)) && key.length() <= 8
                && key.chars().allMatch(c -> c >= 'a' && c <= 'z')
                && contains(original, key.toUpperCase(Locale.ROOT))) {
            values.add(String.join(" ", key.split("")));
            values.add(String.join(".", key.split("")));
        }
        return values;
    }

    public static boolean contains(String text, String key) {
        if (Character.UnicodeScript.of(key.codePointAt(0)) == Character.UnicodeScript.HAN) return text.contains(key);
        for (int from = text.indexOf(key); from >= 0; from = text.indexOf(key, from + 1)) {
            int end = from + key.length();
            if (from > 0 && wordChar(text.codePointBefore(from))) continue;
            if (end == text.length() || !wordChar(text.codePointAt(end))) return true;
        }
        return false;
    }

    private static boolean wordChar(int point) {
        return Character.isLetterOrDigit(point) && Character.UnicodeScript.of(point) != Character.UnicodeScript.HAN;
    }

    static boolean isUnit(String key) { return UNITS.contains(key); }

    public static boolean namedSubject(String normalizedWord) {
        return !OPENERS.contains(normalizedWord) && translations(normalizedWord).isEmpty();
    }

    /** Extract the question's named subjects once, before the publication transaction acquires locks. */
    public static SubjectRequirement subjectRequirement(String question) {
        String text = Normalizer.normalize(question, Normalizer.Form.NFKC);
        boolean mixed = HAN.matcher(text).find();
        boolean comparison = COMPARISON.matcher(text).find();
        String normalized = text.toLowerCase(Locale.ROOT);
        var matcher = WORD.matcher(text);
        var names = new ArrayList<List<String>>();
        while (matcher.find()) {
            String original = matcher.group();
            String key = original.toLowerCase(Locale.ROOT);
            // An unknown lower-case English word alone is not a name signal. A Chinese question
            // with a Latin identifier, or "How does <identifier> …?", supplies a stronger cue.
            if (!mixed && original.equals(key) && !ALIASES.containsKey(key)
                    && !SUBJECT_PREFIX.matcher(text.substring(0, matcher.start())).find()) {
                continue;
            }
            if (isUnit(key) || QUESTION_WORDS.contains(key) || (!namedSubject(key) && !ALIASES.containsKey(key))) continue;
            if (partOfPhrase(normalized, key)) continue;
            var forms = new ArrayList<>(aliases(key, original));
            forms.add(key);
            for (var hint : translations(key)) forms.addAll(hint.alternatives);
            names.add(forms);
        }
        return new SubjectRequirement(names, comparison);
    }

    public static final class SubjectRequirement {
        private static final Pattern LATIN = Pattern.compile("[a-z][a-z0-9]*");
        private static final Pattern CONTINUATION = Pattern.compile("它(?!们)[^a-z。!?;\\r\\n]+[。!?]?");
        private final List<List<String>> names;
        private final boolean comparison;

        private SubjectRequirement(List<List<String>> names, boolean comparison) {
            this.names = names;
            this.comparison = comparison;
        }

        public boolean required() { return !names.isEmpty(); }

        public boolean test(String evidence) {
            // A comparison can have a separate sentence for each named side.
            Predicate<List<String>> present = forms -> forms.stream().anyMatch(form -> contains(evidence, form));
            return !required() || (comparison ? names.stream().anyMatch(present) : names.stream().allMatch(present));
        }

        /** Only an unambiguous singular continuation. Never admit another named product here. */
        public boolean continuesSubject(String previous, String current) {
            return names.size() == 1 && CONTINUATION.matcher(current.strip()).matches()
                    && LATIN.matcher(previous).results().limit(2).count() == 1 && test(previous);
        }
    }

    private static boolean partOfPhrase(String question, String key) {
        for (var concept : CONCEPTS) {
            if (concept.role != Role.PHRASE) continue;
            for (String phrase : concept.en) {
                if (phrase.indexOf(' ') > 0 && contains(phrase, key) && contains(question, phrase)) return true;
            }
        }
        return false;
    }
}
