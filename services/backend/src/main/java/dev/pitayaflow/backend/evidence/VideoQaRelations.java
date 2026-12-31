package dev.pitayaflow.backend.evidence;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.BiPredicate;
import java.util.function.Predicate;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Closed action/object pairs for translated video claims. Never expand a search or invent a
 * quotation. A name or quantity elsewhere in the citation group cannot justify a new pairing.
 */
final class VideoQaRelations {
    private VideoQaRelations() {}

    enum Support { UNKNOWN, MATCH, MISMATCH }

    // The first spelling is the internal key; alternatives are literal, bounded surface forms.
    private static final Map<String, String> VERBS = forms(
            "分配|指派|assign|assigns|assigned|assigning|allocate|allocates|allocated|allocating",
            "调度|安排|schedule|schedules|scheduled|scheduling",
            "运行|执行|run|runs|running|execute|executes|executed|executing",
            "管理|manage|manages|managed|managing",
            "监控|监测|监视|monitor|monitors|monitored|monitoring",
            "处理|process|processes|processed|processing|handle|handles|handled|handling",
            "部署|deploy|deploys|deployed|deploying",
            "上传|upload|uploads|uploaded|uploading", "下载|download|downloads|downloaded|downloading",
            "取消|cancel|cancels|cancelled|canceled|cancelling|canceling",
            "释放|release|releases|released|releasing|free|frees|freed",
            "删除|移除|delete|deletes|deleted|deleting|remove|removes|removed",
            "销毁|destroy|destroys|destroyed|destroying",
            "创建|新建|create|creates|created|creating",
            "清空|清除|clear|clears|cleared|clearing",
            "发送|发出|send|sends|sent|sending",
            "接收|收到|receive|receives|received|receiving",
            "启动|start|starts|started|starting",
            "停止|stop|stops|stopped|stopping",
            "读取|阅读|读|read|reads|reading",
            "购买|买|buy|buys|bought|purchase|purchases|purchased",
            "记|记录|take|takes|took|taking",
            "复习|回顾|review|reviews|reviewed|reviewing");
    private static final Map<String, String> OBJECTS = forms(
            "工作负载|工作负荷|workload|workloads", "任务|task|tasks", "作业|job|jobs",
            "内存|memory", "虚拟内存|virtual memory", "堆内存|heap memory", "资源|resource|resources",
            "请求|request|requests", "响应|response|responses", "缓存|cache|caches",
            "消息|message|messages", "消息队列|message queue|message queues", "线程|thread|threads",
            "进程|process|processes", "文件|file|files", "数据|data", "数据库|database|databases",
            "副本|replica|replicas", "事务|transaction|transactions", "线程池|thread pool|thread pools",
            "容器|container|containers", "镜像|image|images", "服务|service|services",
            "会议|meeting|meetings", "课程|课|class|classes|course|courses", "维护|maintenance",
            "笔记|note|notes", "书|书籍|book|books", "文章|article|articles",
            "音频|audio", "视频|video|videos", "录音|recording|recordings");
    private static final int MAX_PAIRS = 32;
    private static final Set<String> NOTE_TAKING = Set.of("take", "takes", "took", "taking");
    private static final Set<String> RELEASE = Set.of("free", "frees", "freed");
    private static final Set<String> RELEASABLE = Set.of("内存", "虚拟内存", "堆内存", "资源");
    private static final Pattern ADJECTIVE = Pattern.compile(
            "(?i)\\b(?:has|have|offers?|shows?|available|includes?|is|are|with|some|any|more|less|enough|of)$");
    private static final Pattern BARE_IDENTIFIER = Pattern.compile("[a-z][a-z0-9]{1,31}");
    private static final Pattern PRONOUN = Pattern.compile("(?i)we|they|it|he|she|you|this|that");
    // A past participle in a noun phrase ("use downloaded data") is not a second finite
    // action. Do not use it as new support or force the translation to assert that action.
    private static final Pattern MODIFIER = Pattern.compile(
            "(?i)\\b(?:all|the|an?|my|our|their|these|those|holds?|keeps?|stores?|uses?|shows?|retrieves?)$");
    private static final Set<String> TASKS = Set.of("任务", "作业", "工作负载");
    private static final Pattern TIME = Pattern.compile(
            "明天|下周|周[一二三四五六日]|星期|每天|定时|\\d+点|\\b(?:tomorrow|daily|next|at|every|for)\\b");
    private static final Pattern CLAUSE = Pattern.compile(
            "(?<!\\d)\\.(?=\\s|$)|[。；;!?\\r\\n,，]|\\s+(?i:and|but|while)\\s+|但是|而且");
    // Bounded modifiers keep a verb from crossing another verb, an intervening entity, or a clause.
    private static final String GAP = "\\s{0,4}(?:(?:了|着|过|一个|一条|这些|这项)\\s{0,3}|the |a |an |some )?"
            + "(?:\\d{1,12}(?:\\.\\d{1,6})?\\s{0,3}(?:[kmgt]i?b|个|项|条|次)?\\s{0,3}(?:of )?)?";
    private static final Pattern PAIR = Pattern.compile(
            "(" + choices(VERBS) + ")(?![a-z])" + GAP + "(" + choices(OBJECTS) + ")(?![a-z0-9])");

    private static Map<String, String> forms(String... rows) {
        var index = new HashMap<String, String>();
        for (String row : rows) {
            String[] tokens = row.split("\\|");
            for (String token : tokens) index.put(token, tokens[0]);
        }
        return Map.copyOf(index);
    }

    private static String choices(Map<String, String> forms) {
        return forms.keySet().stream().sorted(Comparator.comparingInt(String::length).reversed())
                .map(word -> (word.charAt(0) < 128 ? "(?<![a-z0-9])" : "") + Pattern.quote(word))
                .collect(Collectors.joining("|"));
    }

    private record Pair(String clause, String subject, String action, String object) {
        boolean alignsWith(Pair source) {
            if (!object.equals(source.object)) return false;
            if (!action.equals(source.action)) {
                // Placement of work is the only conditional equivalence. Never bridge an
                // appointment, maintenance window, temporal instruction, or storage allocation.
                if (!TASKS.contains(object) || !isPlacement(action) || !isPlacement(source.action)
                        || temporal(clause) || temporal(source.clause)) {
                    return false;
                }
            }
            return true;
        }

        private static boolean isPlacement(String verb) {
            return "分配".equals(verb) || "调度".equals(verb);
        }

        private static boolean temporal(String clause) {
            return TIME.matcher(clause.toLowerCase(Locale.ROOT)).find();
        }
    }

    /** Resolve names and technical roles before testing for conflicts between matching clauses. */
    private static Predicate<String> actorFilter(String subject) {
        if (subject.isEmpty() || PRONOUN.matcher(subject).matches()) return value -> true;
        var named = VideoQaVocabulary.subjectRequirement(subject);
        String key = subject.toLowerCase(Locale.ROOT);
        var roles = VideoQaVocabulary.assertions(key).stream().filter(VideoQaVocabulary.Hint::required).toList();
        // A stand-alone lower-case identifier in actor position is stronger than a question token.
        boolean literal = BARE_IDENTIFIER.matcher(subject).matches() && VideoQaVocabulary.namedSubject(key)
                && !VideoQaVocabulary.isUnit(key);
        var aliases = literal ? VideoQaVocabulary.aliases(key, subject) : List.<String>of();
        return candidate -> {
            String source = candidate.toLowerCase(Locale.ROOT);
            if (!named.test(source)) return false;
            if (literal && !VideoQaVocabulary.contains(source, key)
                    && aliases.stream().noneMatch(alias -> VideoQaVocabulary.contains(source, alias))) {
                return false;
            }
            if (roles.isEmpty()) return true;
            // A same-language paraphrase can repeat the original role rather than its translation.
            var sameLanguage = VideoQaVocabulary.assertions(source);
            return roles.stream().allMatch(role -> role.appearsIn(source) || sameLanguage.contains(role));
        };
    }

    static Support check(String evidence, String claim, BiPredicate<String, String> clauseSupported) {
        var expected = pairs(claim);
        if (expected.isEmpty()) return Support.UNKNOWN;
        for (String clause : CLAUSE.split(claim)) {
            if (!clause.isBlank() && expected.stream().noneMatch(wanted -> wanted.clause.equals(clause.strip()))) {
                return Support.MISMATCH;
            }
        }
        var actual = pairs(evidence);
        if (expected.size() > MAX_PAIRS || actual.size() > MAX_PAIRS) return Support.MISMATCH;
        for (var wanted : expected) {
            var actor = actorFilter(wanted.subject);
            boolean found = false;
            for (var given : actual) {
                if (!wanted.alignsWith(given) || !actor.test(given.subject)) continue;
                if (!clauseSupported.test(given.clause, wanted.clause)) return Support.MISMATCH;
                found = true;
            }
            if (!found) return Support.MISMATCH;
        }
        return Support.MATCH;
    }

    private static List<Pair> pairs(String text) {
        var result = new ArrayList<Pair>();
        for (String clause : CLAUSE.split(text)) {
            var matcher = PAIR.matcher(clause.toLowerCase(Locale.ROOT));
            while (matcher.find()) {
                String subject = clause.substring(0, Math.min(matcher.start(), clause.length())).strip();
                String verb = matcher.group(1);
                if (verb.endsWith("ed") && MODIFIER.matcher(subject).find()) continue;
                String object = OBJECTS.get(matcher.group(2));
                if (NOTE_TAKING.contains(verb) && !"笔记".equals(object)) continue;
                if (RELEASE.contains(verb) && (!RELEASABLE.contains(object)
                        || "free".equals(verb) && (subject.isEmpty() || ADJECTIVE.matcher(subject).find()))) {
                    continue;
                }
                result.add(new Pair(clause.strip(), subject, VERBS.get(verb), object));
                if (result.size() > MAX_PAIRS) return result; // Overflow rejects the check, never a partial match.
            }
        }
        return result;
    }
}
