package dev.pitayaflow.backend.watch;

import dev.pitayaflow.backend.watch.CommentWatchGuard.GuardDecision;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Component;

/**
 * Stateless rule-based triage router for creator comment watch.
 *
 * <p>Routing priority (strict fail-safe order):
 * <ol>
 *   <li>{@link CommentWatchGuard} security block -&gt; {@code GUARD_BLOCKED}</li>
 *   <li>Questions, help-seeking, corrections, or negative feedback -&gt; {@code NEEDS_REPLY}
 *       (never misclassified as praise or chatter, even when combined with praise words)</li>
 *   <li>Pure short praise / bookmark / three-combo comments -&gt; {@code PRAISE_FAST}
 *       with a template reply picked from the creator's pool (skips LLM)</li>
 *   <li>Low-signal {@code @mention} chatter, pure emoji, or filler tokens -&gt; {@code CHATTER}
 *       (or {@code AUTO_IGNORED} when {@code autoClearChatter} is enabled)</li>
 *   <li>Fallback for any other substantive comment -&gt; {@code NEEDS_REPLY}</li>
 * </ol>
 */
@Component
public final class CommentWatchFastPath {
    public static final String LANE_NEEDS_REPLY = "NEEDS_REPLY";
    public static final String LANE_PRAISE_FAST = "PRAISE_FAST";
    public static final String LANE_CHATTER = "CHATTER";
    public static final String LANE_GUARD_BLOCKED = "GUARD_BLOCKED";
    public static final String LANE_AUTO_IGNORED = "AUTO_IGNORED";

    public static final List<String> DEFAULT_PRAISE_REPLY_POOL = List.of(
            "感谢支持！欢迎随时在评论区交流技术细节～",
            "谢谢三连和鼓励，后续会继续更新同类硬核复盘！",
            "很高兴对你有帮助，欢迎收藏随时回看～");

    private static final int MAX_PRAISE_LENGTH = 48;

    private static final Pattern QUESTION_SIGNAL = Pattern.compile(
            "[?？]|请问|请教|求教|问一下|想问|有个问题|疑惑|疑问|不太懂|没听懂|没看懂|看不懂|听不懂|"
                    + "为什么|为何|怎么|如何|怎样|能否|是否|可以吗|行吗|对吗|是不是|哪里|哪个|什么意思|啥意思|"
                    + "求助|求问|求源码|求课件|求ppt|展开讲|举个例子|"
                    + "\\b(?:how\\s+to|why\\s+does|why\\s+is|what\\s+is|could\\s+you|can\\s+you)\\b",
            Pattern.CASE_INSENSITIVE);

    private static final Pattern CORRECTION_SIGNAL = Pattern.compile(
            "错了|有误|不对|写错了|讲错了|说错了|漏了|遗漏|笔误|勘误|\\bbug\\b|报错|跑不通|编译不过|"
                    + "不严谨|有问题|有歧义|纠正|更正|反了吧|搞反了|其实应该|应该不是",
            Pattern.CASE_INSENSITIVE);

    private static final Pattern NEGATIVE_SIGNAL = Pattern.compile(
            "听不清|太糊了|模糊|卡顿|杂音|声音太小|没声音|音画不同步|语速太快|太快了|太慢了|太水|"
                    + "没讲清楚|不清楚|糊涂|失望|差评|误导|太乱|看不清|太啰嗦|劝退|不好|垃圾|难懂|听晕了|绕晕了",
            Pattern.CASE_INSENSITIVE);

    private static final Pattern CONTRASTIVE_SIGNAL = Pattern.compile(
            "但是|不过|可惜|就是有点|只是|缺点|建议改进|希望能改进");

    private static final Pattern PRAISE_SIGNAL = Pattern.compile(
            "讲得(?:真|太|超|非常|很)?好|讲的(?:真|太|超|非常|很)?好|干货|已三连|三连|点赞|收藏|"
                    + "马住|码住|\\bmark\\b|学习了|学到了|受教了|太强了|好强|牛逼|牛批|厉害|"
                    + "感谢(?:分享|博主|up|大佬|老师)|谢谢(?:分享|博主|up|大佬|老师)|很清晰|清晰易懂|"
                    + "通俗易懂|宝藏|实用|有用|太赞了|真不错|很好|棒棒|点个赞|关注了|支持(?:一下|博主|up)|"
                    + "加油|收藏吃灰|先马后看|安排上了|硬核",
            Pattern.CASE_INSENSITIVE);

    private static final Pattern MENTION_TOKEN = Pattern.compile("@[\\p{L}\\p{N}_-]+");
    private static final Pattern STRIP_DECORATION = Pattern.compile(
            "[\\s\\p{P}\\p{S}\\u200D\\uFE0F]+");

    private static final Set<String> CHATTER_TOKENS = Set.of(
            "顶", "顶一下", "顶顶", "666", "6666", "66666", "来了", "我来了", "打卡", "滴滴",
            "路过", "前排", "第一", "沙发", "火钳刘明", "哈哈哈", "哈哈", "哈哈哈哈", "hhh", "hh",
            "lol", "ok", "okay", "1", "111", "蹲", "蹲一个", "插眼", "cy", "占楼", "围观",
            "吃瓜", "awsl", "yyds", "tql", "牛", "赞", "冲", "冲冲冲", "打卡学习", "快来看", "来看看");

    public record RouteDecision(
            String lane,
            String primaryReason,
            String secondaryReason,
            List<String> guardFlags,
            @Nullable String draftReply,
            boolean skipLlm,
            int priorityScore,
            String riskReason) {
        public RouteDecision(
                String lane,
                String primaryReason,
                String secondaryReason,
                List<String> guardFlags,
                @Nullable String draftReply,
                boolean skipLlm) {
            this(lane, primaryReason, secondaryReason, guardFlags, draftReply, skipLlm,
                    defaultPriority(lane, primaryReason, secondaryReason),
                    defaultRisk(lane, primaryReason, secondaryReason));
        }
    }

    public static int defaultPriority(String lane, String primaryReason, @Nullable String secondaryReason) {
        if (LANE_GUARD_BLOCKED.equals(lane)) {
            return 65;
        }
        if ("CORRECTION_FEEDBACK".equals(primaryReason) || "CORRECTION_FEEDBACK".equals(secondaryReason)) {
            return 95;
        }
        if ("NEGATIVE_SENTIMENT".equals(primaryReason) || "NEGATIVE_SENTIMENT".equals(secondaryReason)) {
            return 88;
        }
        if ("AUDIENCE_QUESTION".equals(primaryReason)) {
            return 80;
        }
        if ("CONSTRUCTIVE_CAVEAT".equals(primaryReason)) {
            return 72;
        }
        if (LANE_NEEDS_REPLY.equals(lane)) {
            return 60;
        }
        if (LANE_PRAISE_FAST.equals(lane)) {
            return 35;
        }
        return 15;
    }

    public static String defaultRisk(String lane, String primaryReason, @Nullable String secondaryReason) {
        if (LANE_GUARD_BLOCKED.equals(lane)) {
            return primaryReason == null || primaryReason.isBlank() ? "SECURITY_GUARD_BLOCKED" : primaryReason;
        }
        if ("CORRECTION_FEEDBACK".equals(primaryReason) || "CORRECTION_FEEDBACK".equals(secondaryReason)) {
            return "FACTUAL_CORRECTION_RISK";
        }
        if ("NEGATIVE_SENTIMENT".equals(primaryReason) || "NEGATIVE_SENTIMENT".equals(secondaryReason)) {
            return "EXPERIENCE_COMPLAINT_RISK";
        }
        return "NONE";
    }

    private final CommentWatchGuard guard;

    public CommentWatchFastPath(CommentWatchGuard guard) {
        this.guard = guard;
    }

    public RouteDecision classify(
            String rawBody,
            @Nullable List<String> praiseReplyPool,
            boolean autoClearChatter) {
        String text = rawBody == null ? "" : rawBody.strip();

        // 1. Security guard runs first and overrides every other lane.
        GuardDecision guardDecision = guard.evaluate(text);
        if (guardDecision.blocked()) {
            String secondary = guardDecision.secondaryReason() != null
                    ? guardDecision.secondaryReason()
                    : "GUARD_POLICY_MATCH";
            return new RouteDecision(
                    LANE_GUARD_BLOCKED,
                    guardDecision.primaryReason(),
                    secondary,
                    guardDecision.flags(),
                    null,
                    true);
        }

        // 2. Questions, corrections, negative feedback, or contrastive caveats always require reply.
        boolean hasQuestion = QUESTION_SIGNAL.matcher(text).find();
        boolean hasCorrection = CORRECTION_SIGNAL.matcher(text).find();
        boolean hasNegative = NEGATIVE_SIGNAL.matcher(text).find();
        boolean hasPraise = PRAISE_SIGNAL.matcher(text).find();
        boolean hasContrast = CONTRASTIVE_SIGNAL.matcher(text).find();

        if (hasQuestion || hasCorrection || hasNegative) {
            String primary;
            String secondary;
            if (hasQuestion) {
                primary = "AUDIENCE_QUESTION";
                if (hasCorrection) {
                    secondary = "CORRECTION_FEEDBACK";
                } else if (hasNegative) {
                    secondary = "NEGATIVE_SENTIMENT";
                } else if (hasPraise) {
                    secondary = "MIXED_WITH_PRAISE";
                } else {
                    secondary = "TECHNICAL_OR_LEARNING_INQUIRY";
                }
            } else if (hasCorrection) {
                primary = "CORRECTION_FEEDBACK";
                secondary = hasNegative ? "NEGATIVE_SENTIMENT" : "NEEDS_CREATOR_VERIFICATION";
            } else {
                primary = "NEGATIVE_SENTIMENT";
                secondary = hasPraise ? "MIXED_WITH_PRAISE" : "QUALITY_OR_EXPERIENCE_CONCERN";
            }
            return new RouteDecision(LANE_NEEDS_REPLY, primary, secondary, List.of(), null, false);
        }

        if (hasContrast && text.length() > 12) {
            return new RouteDecision(
                    LANE_NEEDS_REPLY,
                    "CONSTRUCTIVE_CAVEAT",
                    hasPraise ? "MIXED_WITH_PRAISE" : "CREATOR_REVIEW_RECOMMENDED",
                    List.of(),
                    null,
                    false);
        }

        // 3. Pure short praise / bookmark / three-combo fast path (skips LLM).
        if (hasPraise && text.length() <= MAX_PRAISE_LENGTH) {
            String draft = pickPraiseReply(text, praiseReplyPool);
            return new RouteDecision(
                    LANE_PRAISE_FAST,
                    "PURE_PRAISE_OR_BOOKMARK",
                    "TEMPLATE_REPLY_READY",
                    List.of(),
                    draft,
                    true);
        }

        // 4. Low-signal chatter (@mention noise, pure emoji, filler tokens).
        if (isLowSignalChatter(text)) {
            if (autoClearChatter) {
                return new RouteDecision(
                        LANE_AUTO_IGNORED,
                        "AUTO_CLEARED_CHATTER",
                        "LOW_SIGNAL_CHATTER",
                        List.of(),
                        null,
                        true);
            }
            return new RouteDecision(
                    LANE_CHATTER,
                    "LOW_SIGNAL_CHATTER",
                    "CANDIDATE_FOR_BATCH_IGNORE",
                    List.of(),
                    null,
                    true);
        }

        // 5. Fail-safe default: keep substantive or ambiguous comments for creator review.
        return new RouteDecision(
                LANE_NEEDS_REPLY,
                "GENERAL_SUBSTANTIVE_COMMENT",
                "CREATOR_REVIEW_RECOMMENDED",
                List.of(),
                null,
                false);
    }

    private static boolean isLowSignalChatter(String text) {
        if (text.isEmpty()) {
            return true;
        }
        boolean hasMention = MENTION_TOKEN.matcher(text).find();
        String withoutMentions = MENTION_TOKEN.matcher(text).replaceAll("").trim();
        String core = STRIP_DECORATION.matcher(withoutMentions).replaceAll("").toLowerCase(Locale.ROOT);
        if (core.isEmpty()) {
            return true;
        }
        if (CHATTER_TOKENS.contains(core)) {
            return true;
        }
        return hasMention && core.length() <= 6;
    }

    private static String pickPraiseReply(String seedText, @Nullable List<String> customPool) {
        List<String> pool = (customPool == null || customPool.isEmpty())
                ? DEFAULT_PRAISE_REPLY_POOL
                : customPool;
        int index = Math.floorMod(seedText.hashCode(), pool.size());
        return pool.get(index);
    }
}
