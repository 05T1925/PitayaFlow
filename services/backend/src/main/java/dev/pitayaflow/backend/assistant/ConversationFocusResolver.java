package dev.pitayaflow.backend.assistant;

import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.lang.Nullable;

/** 仅解析追问目标。允许复用时，调用方仍须回查上轮引用及其当前原文。 */
public final class ConversationFocusResolver {
    public enum FocusAction {
        REPEAT_EXACT_QUOTE, SHIFT_WINDOW, SWITCH_VIDEO, COMPARE_COURSES,
        PRIVACY_BOUNDARY_HANDOFF, NEW_TOPIC_OR_GENERAL
    }

    public record FocusContext(long ownerId, long sessionOwnerId, @Nullable String priorVideoId,
            long priorSourceVersion, long priorEvidenceRevision, @Nullable String currentVideoId,
            long currentSourceVersion, long currentEvidenceRevision, boolean videoWithdrawn,
            long turnSeqExpected, long turnSeqActual, @Nullable Long priorAnchorEndMs,
            boolean privateInterviewOrigin) {}

    public record Resolution(FocusAction action, boolean canReusePriorEvidence, String reasonCode,
            @Nullable Long shiftStartMs, @Nullable Long shiftEndMs, boolean privacyIsolated) {
        public List<Long> targetWindowMs() {
            return shiftStartMs == null ? List.of() : List.of(shiftStartMs, shiftEndMs);
        }
    }

    private static final Pattern REPEAT = Pattern.compile(
            "(?:刚才|刚刚|上轮|上一[句条轮]|上面|之前|复述|重复|再说|再读|再看|再给).{0,12}(?:原话|原文|原句|引文)"
                    + "|(?:原话|原句|原文)(?:是|怎么|再|呢|说了)|repeat\\s+(?:the\\s+)?quote", Pattern.CASE_INSENSITIVE);
    private static final Pattern SHIFT = Pattern.compile(
            "(前面?|后面?|接下来|往前|往后|之后|之前|下|上)\\s*([一二两12])\\s*分钟"
                    + "|\\b(next|previous|last)\\s+(?:(two|2)\\s+)?minutes?\\b", Pattern.CASE_INSENSITIVE);
    private static final Pattern SWITCH = Pattern.compile(
            "换(?:到|个|成|一门|一节|另一门|一部|一个)?(?:课|视频)|另[一1](?:门|个|部)(?:课|视频)"
                    + "|隔壁.{0,24}(?:课|视频)|switch\\s+(?:course|video)", Pattern.CASE_INSENSITIVE);
    private static final Pattern COMPARE = Pattern.compile(
            "(?:对比|比较|对照).{0,16}(?:两|2)(?:门课|个视频|部视频)"
                    + "|(?:两|2)(?:门课|个视频|部视频).{0,80}(?:不同|区别|差异|对比|比较|对照)"
                    + "|compare\\s+(?:these\\s+|two\\s+)?courses", Pattern.CASE_INSENSITIVE);
    private static final Pattern POPULARITY = Pattern.compile(
            "热门|热度|受欢迎|点赞|弹幕|播放|人气|评论数|流量|popular|views|likes", Pattern.CASE_INSENSITIVE);
    private static final Pattern HANDOFF = Pattern.compile("(?:去|到|用|找|看|转入|转向)公开课|公开课.{0,8}(?:补习|补课|补强)");
    private static final List<String> PUBLIC_TOPICS = List.of("缓存一致性", "缓存穿透", "缓存击穿", "缓存雪崩",
            "故障切换", "主从复制", "分布式锁", "事务隔离", "事务消息", "消息幂等", "索引优化", "限流",
            "死锁", "垃圾回收", "线程池", "布隆过滤器", "Redis", "MySQL", "Java", "TCP", "HTTP");

    private ConversationFocusResolver() {}

    public static FocusAction classify(String message, boolean privateOrigin) {
        boolean compare = COMPARE.matcher(message).find() && !POPULARITY.matcher(message).find();
        boolean change = SWITCH.matcher(message).find();
        if (HANDOFF.matcher(message).find() || (privateOrigin && (change || compare))) {
            return FocusAction.PRIVACY_BOUNDARY_HANDOFF;
        }
        if (compare) return FocusAction.COMPARE_COURSES;
        if (change) return FocusAction.SWITCH_VIDEO;
        if (SHIFT.matcher(message).find()) return FocusAction.SHIFT_WINDOW;
        if (REPEAT.matcher(message).find()) return FocusAction.REPEAT_EXACT_QUOTE;
        return FocusAction.NEW_TOPIC_OR_GENERAL;
    }

    /** 仅返回明确选中的词条，不截取用户原句作为公开查询。 */
    public static String selectedPublicTopic(String message) {
        Matcher handoff = HANDOFF.matcher(message);
        if (!handoff.find()) return "";
        String selection = message.substring(handoff.end()).replaceFirst("^(?:补习|学习|补课|补强|看看|一下|这道题的|这个知识点|[：: ])*", "");
        for (String topic : PUBLIC_TOPICS) {
            if (selection.matches("(?i)" + Pattern.quote(topic) + "(?:[。？！?!]|$).*")) return topic;
        }
        return "";
    }

    public static Resolution resolve(String message, FocusContext context) {
        return resolve(message, context, null);
    }

    static Resolution resolve(String message, FocusContext context, @Nullable Long fixedStartMs) {
        FocusAction action = classify(message, context.privateInterviewOrigin());
        boolean isolated = action == FocusAction.PRIVACY_BOUNDARY_HANDOFF || context.privateInterviewOrigin();
        if (isolated) return new Resolution(action, false, "PRIVACY_ISOLATED", null, null, true);
        String reason = guard(context);
        if (!"VERIFIED".equals(reason)) return new Resolution(action, false, reason, null, null, false);
        if (action == FocusAction.REPEAT_EXACT_QUOTE) {
            return new Resolution(action, true, "VERIFIED", null, null, false);
        }
        if (action == FocusAction.SHIFT_WINDOW && context.priorAnchorEndMs() != null) {
            Matcher shift = SHIFT.matcher(message);
            if (!shift.find()) throw new IllegalStateException("缺少移窗方向");
            boolean backward = shift.group(1) == null ? !"next".equalsIgnoreCase(shift.group(3))
                    : shift.group(1).contains("前") || shift.group(1).equals("上");
            long width = shift.group(4) != null || (shift.group(2) != null && "二两2".contains(shift.group(2)))
                    ? 120_000L : 60_000L;
            long anchor = backward && fixedStartMs != null ? fixedStartMs : context.priorAnchorEndMs();
            if (anchor >= 0 && anchor <= Long.MAX_VALUE - width && (!backward || anchor > 0)) {
                return new Resolution(action, false, "SCOPE_SHIFTED", backward ? Math.max(0L, anchor - width) : anchor,
                        backward ? anchor : anchor + width, false);
            }
        }
        return new Resolution(action, false, "SCOPE_SHIFTED", null, null, false);
    }

    private static String guard(FocusContext context) {
        if (context.ownerId() <= 0 || context.ownerId() != context.sessionOwnerId()) return "OWNER_MISMATCH";
        if (context.videoWithdrawn()) return "VIDEO_WITHDRAWN";
        if (context.priorVideoId() == null || context.priorVideoId().isBlank()
                || !context.priorVideoId().equals(context.currentVideoId())) return "SCOPE_SHIFTED";
        if (context.priorSourceVersion() <= 0 || context.priorSourceVersion() != context.currentSourceVersion()) {
            return "VERSION_CHANGED";
        }
        if (context.priorEvidenceRevision() <= 0 || context.priorEvidenceRevision() != context.currentEvidenceRevision()) {
            return "REVISION_CHANGED";
        }
        if (context.turnSeqExpected() < 1 || context.turnSeqExpected() != context.turnSeqActual()) {
            return "TURN_OUT_OF_ORDER";
        }
        return "VERIFIED";
    }
}
