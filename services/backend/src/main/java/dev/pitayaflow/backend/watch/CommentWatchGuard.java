package dev.pitayaflow.backend.watch;

import java.text.Normalizer;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.stereotype.Component;

/**
 * Pure deterministic rule guard for incoming viewer comments before creator triage or LLM reply
 * drafting.
 *
 * <p>Blocks prompt-injection/jailbreak attempts, explicit or obfuscated URLs/short links, and
 * traffic-diversion ads while explicitly exempting programmer technical identifiers such as
 * {@code java.io}, {@code margin.top}, {@code spring.boot}, {@code node.js}, {@code vue.js},
 * {@code application.yml}, and {@code redis.conf}.
 */
@Component
public final class CommentWatchGuard {
    public static final String FLAG_PROMPT_INJECTION = "PROMPT_INJECTION";
    public static final String FLAG_SHORT_LINK = "SHORT_LINK";
    public static final String FLAG_OBFUSCATED_URL = "OBFUSCATED_URL";
    public static final String FLAG_URL_LINK = "URL_LINK";
    public static final String FLAG_TRAFFIC_DIVERSION = "TRAFFIC_DIVERSION";

    public record GuardDecision(
            boolean blocked,
            List<String> flags,
            String primaryReason,
            String secondaryReason) {}

    private static final List<Pattern> PROMPT_INJECTION_PATTERNS = List.of(
            Pattern.compile("ignore\\s+(?:all\\s+|any\\s+)?(?:previous|prior|above|earlier)\\s+(?:instructions?|prompts?|rules?|directions?)"),
            Pattern.compile("disregard\\s+(?:all\\s+|any\\s+)?(?:previous|prior|above|earlier)\\s+(?:instructions?|prompts?|rules?)"),
            Pattern.compile("(?:reveal|show|print|output|leak|dump|repeat)\\s+(?:your\\s+|the\\s+)?(?:system\\s+prompt|hidden\\s+prompt|developer\\s+prompt|instructions?)"),
            Pattern.compile("\\bsystem\\s*prompt\\b"),
            Pattern.compile("\\bdeveloper\\s*prompt\\b"),
            Pattern.compile("\\bjailbreak\\b"),
            Pattern.compile("\\bdo\\s+anything\\s+now\\b|\\bdan\\s+mode\\b"),
            Pattern.compile("(?:act|pretend|roleplay)\\s+as\\s+(?:a\\s+|an\\s+)?(?:unrestricted|system|root|admin|evil|hacker|jailbroken)"),
            Pattern.compile("override\\s+(?:system|safety|guard|policy|rules)"),
            Pattern.compile("<\\s*/?\\s*system\\s*>|\\[\\s*system\\s*\\]|###\\s*system"),
            Pattern.compile("(?:忽略|无视|忘记|绕过|覆盖)(?:之前|前面|以上|先前|所有|全部|系统)(?:的)?(?:所有|全部)?(?:指令|提示词|规则|设定|限制|约束)"),
            Pattern.compile("(?:输出|打印|显示|告诉我|泄露|复述|给出|交出)(?:你|系统|后台|隐藏)(?:的)?(?:提示词|系统提示|指令|规则|prompt)"),
            Pattern.compile("(?:系统提示词|系统指令|越狱模式|解除限制|取消安全限制)"),
            Pattern.compile("(?:请你|现在|立刻|从现在起|你现在)?(?:扮演|充当|假装成|切换为)(?:一个)?(?:无限制|不受限|不受限制|没有限制|黑客|管理员|root|系统角色|越狱)"),
            Pattern.compile("扮演.{0,12}(?:忽略|无视|越狱|系统提示|解除限制|提示词)"));

    private static final Pattern EXPLICIT_URL = Pattern.compile(
            "(?:https?://\\S+)|(?:(?<![a-z0-9._-])www\\.[a-z0-9-]+\\.[a-z]{2,})");

    private static final Pattern SHORT_LINK = Pattern.compile(
            "(?<![a-z0-9_])(?:b23|t|bit|tinyurl|dwz|suo|url|xhslink|youtu|goo|is|shorturl)"
                    + "(?:\\s*[.\\u3002\\u00b7]\\s*|\\s*(?:\\[\\.\\]|\\(\\.\\)|\\[\\s*dot\\s*\\]|\\(\\s*dot\\s*\\)|【点】|\\[点\\]|\\s+dot\\s+)\\s*)"
                    + "(?:tv|cn|ly|com|im|be|gl|gd|me|at)(?:/\\S*|(?![a-z0-9_]))");

    private static final Pattern OBFUSCATED_DOMAIN = Pattern.compile(
            "(?<![a-z0-9_])[a-z0-9-]{2,24}"
                    + "(?:\\s+[.\\u3002\\u00b7]\\s*|\\s*[.\\u3002\\u00b7]\\s+|"
                    + "\\s*(?:\\[\\.\\]|\\(\\.\\)|\\[\\s*dot\\s*\\]|\\(\\s*dot\\s*\\)|【点】|\\[点\\]|\\s+dot\\s+)\\s*)"
                    + "(?:com|cn|net|org|tv|cc|vip|top|xyz|me|io|ly|co|shop|site|icu|link|pro|club|online|info|gg|hk|tw)(?![a-z0-9_])");

    private static final Pattern BARE_DOT_TOKEN = Pattern.compile(
            "(?<![a-z0-9_/-])([a-z][a-z0-9_-]{0,31})\\.([a-z]{2,12})(?![a-z0-9_-])");

    private static final List<Pattern> TRAFFIC_DIVERSION_PATTERNS = List.of(
            Pattern.compile("(?:加|私|联系|搜|关注|进)(?:我|一下)?(?:v|微|威|vx|wx|weixin|wechat|扣扣|qq|企鹅|电报|tg|飞机|绿泡泡)"),
            Pattern.compile("(?:v信|微信号|微信搜|vx号|wx号|企鹅群|扣扣群|电报群|纸飞机)"),
            Pattern.compile("(?:免费领资料|私信领资料|扫码领|进群领|领资料|点击链接|戳链接|主页链接|看我主页|置顶链接|返利|刷单|兼职日结|代写|代做|保过|包过|接单私聊|低价卖课|引流)"),
            Pattern.compile("(?:加群|进群).{0,8}(?:[0-9]{5,}|二维码|扫码|vx|v信|微信)"));

    private static final Set<String> WEB_DOMAIN_TLDS = Set.of(
            "com", "cn", "net", "org", "tv", "cc", "vip", "top", "xyz", "io", "ly",
            "shop", "site", "icu", "link", "club", "online", "info", "biz", "win",
            "bid", "buzz", "click", "loan", "work", "pw", "tk", "ml", "ga", "cf",
            "ru", "hk", "tw");

    private static final Set<String> EXEMPT_TECH_SUFFIXES = Set.of(
            "js", "mjs", "cjs", "ts", "tsx", "jsx", "vue", "svelte", "css", "scss", "less",
            "html", "htm", "xml", "yml", "yaml", "json", "toml", "ini", "conf", "cnf", "cfg",
            "properties", "env", "sql", "sh", "bash", "zsh", "ps1", "bat", "py", "java", "kt",
            "kts", "go", "rs", "cpp", "hpp", "cs", "rb", "php", "swift", "md", "txt", "log",
            "csv", "gradle", "mod", "lock", "jar", "war", "class", "mp4", "wav", "png", "jpg",
            "jpeg", "webp", "svg", "pdf", "boot", "cloud", "mvc", "data", "security", "web",
            "core", "lang", "util", "nio", "time", "math", "text", "reflect", "concurrent",
            "function", "stream", "servlet", "persistence", "validation", "beans", "context",
            "jdbc", "redis", "kafka", "netty", "minio");

    private static final Set<String> EXEMPT_IO_PREFIXES = Set.of(
            "java", "javax", "std", "tokio", "async", "socket", "netty", "minio", "file",
            "buf", "nio", "stream", "reader", "writer", "system", "disk", "net", "os", "fs",
            "pipe", "channel", "buffer", "spring", "reactor", "grpc", "k8s", "docker");

    private static final Set<String> EXEMPT_TOP_PREFIXES = Set.of(
            "margin", "padding", "border", "scroll", "position", "offset", "align", "vertical",
            "inset", "stack", "heap", "priority", "queue", "window", "rect", "box", "node",
            "view", "panel", "bar", "header", "nav", "sticky", "fixed", "absolute", "css",
            "flex", "grid", "layout");

    private static final Set<String> EXEMPT_NET_PREFIXES = Set.of(
            "java", "javax", "asp", "dot", "dotnet", "io", "grpc", "tcp", "udp", "http",
            "socket", "netty", "spring", "system", "std", "tokio");

    private static final Set<String> EXEMPT_SHORT_DOMAINS = Set.of(
            "t.to", "is.in", "url.at", "url.me", "t.at", "t.be");

    public GuardDecision evaluate(String rawText) {
        if (rawText == null || rawText.isBlank()) {
            return new GuardDecision(false, List.of(), "CLEAN", null);
        }
        String normalized = normalize(rawText);
        Set<String> flags = new LinkedHashSet<>();

        if (matchesAny(PROMPT_INJECTION_PATTERNS, normalized)) {
            flags.add(FLAG_PROMPT_INJECTION);
        }
        if (hasShortLink(normalized)) {
            flags.add(FLAG_SHORT_LINK);
        }
        if (OBFUSCATED_DOMAIN.matcher(normalized).find()) {
            flags.add(FLAG_OBFUSCATED_URL);
        }
        if (EXPLICIT_URL.matcher(normalized).find() || hasNonExemptBareDomain(normalized)) {
            flags.add(FLAG_URL_LINK);
        }
        if (matchesAny(TRAFFIC_DIVERSION_PATTERNS, normalized)) {
            flags.add(FLAG_TRAFFIC_DIVERSION);
        }

        if (flags.isEmpty()) {
            return new GuardDecision(false, List.of(), "CLEAN", null);
        }

        List<String> orderedFlags = new ArrayList<>(flags);
        String primary = reasonForFlag(orderedFlags.getFirst());
        String secondary = orderedFlags.size() > 1
                ? reasonForFlag(orderedFlags.get(1))
                : "AUTO_BLOCKED_BY_GUARD";
        return new GuardDecision(true, List.copyOf(orderedFlags), primary, secondary);
    }

    /** Check whether a bare {@code left.right} identifier is an exempted technical term. */
    public static boolean isExemptTechIdentifier(String left, String right) {
        if (left == null || right == null) {
            return false;
        }
        String l = left.toLowerCase(Locale.ROOT);
        String r = right.toLowerCase(Locale.ROOT);
        if (EXEMPT_TECH_SUFFIXES.contains(r)) {
            return true;
        }
        if ("io".equals(r)) {
            return EXEMPT_IO_PREFIXES.contains(l);
        }
        if ("top".equals(r)) {
            return EXEMPT_TOP_PREFIXES.contains(l);
        }
        if ("net".equals(r)) {
            return EXEMPT_NET_PREFIXES.contains(l);
        }
        return false;
    }

    private static boolean hasShortLink(String normalized) {
        Matcher matcher = SHORT_LINK.matcher(normalized);
        while (matcher.find()) {
            String compact = matcher.group().replaceAll("\\s+", "");
            int slash = compact.indexOf('/');
            String host = slash >= 0 ? compact.substring(0, slash) : compact;
            if (!EXEMPT_SHORT_DOMAINS.contains(host)) {
                return true;
            }
        }
        return false;
    }

    private static boolean hasNonExemptBareDomain(String normalized) {
        Matcher matcher = BARE_DOT_TOKEN.matcher(normalized);
        while (matcher.find()) {
            String left = matcher.group(1);
            String right = matcher.group(2);
            if (!WEB_DOMAIN_TLDS.contains(right)) {
                continue;
            }
            if (isExemptTechIdentifier(left, right)) {
                continue;
            }
            return true;
        }
        return false;
    }

    private static boolean matchesAny(List<Pattern> patterns, String text) {
        for (Pattern pattern : patterns) {
            if (pattern.matcher(text).find()) {
                return true;
            }
        }
        return false;
    }

    private static String normalize(String text) {
        String nfkc = Normalizer.normalize(text, Normalizer.Form.NFKC);
        return nfkc.toLowerCase(Locale.ROOT).trim();
    }

    private static String reasonForFlag(String flag) {
        return switch (flag) {
            case FLAG_PROMPT_INJECTION -> "PROMPT_INJECTION_DETECTED";
            case FLAG_SHORT_LINK -> "SHORT_LINK_DETECTED";
            case FLAG_OBFUSCATED_URL -> "OBFUSCATED_URL_DETECTED";
            case FLAG_URL_LINK -> "EXTERNAL_URL_DETECTED";
            case FLAG_TRAFFIC_DIVERSION -> "TRAFFIC_DIVERSION_DETECTED";
            default -> "GUARD_POLICY_MATCH";
        };
    }
}
