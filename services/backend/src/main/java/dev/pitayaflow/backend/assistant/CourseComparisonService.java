package dev.pitayaflow.backend.assistant;

import dev.pitayaflow.backend.ApiError;
import dev.pitayaflow.backend.VideoSegmentOrigin;
import dev.pitayaflow.backend.retrieval.LexicalTokenizer;
import java.text.Normalizer;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.regex.MatchResult;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Service;

/** 按两个独立的发布快照检索原文，返回前在同一条当前读中复核两侧。 */
@Service
public final class CourseComparisonService {
    private static final Pattern VIDEO_ID = Pattern.compile("[A-Za-z0-9_-]{1,36}");
    private static final Pattern CONDITIONS = Pattern.compile(
            "(?:开启|启用|关闭|禁用|仅在|只在)[^，,。；;.!！？?\\r\\n]{1,40}?(?:时|后|下|(?=[，,。；;.!！？?]|$))"
                    + "|单机|集群|高并发|低并发|单节点|多节点|主从|分布式"
                    + "|\\b(?:only when|when|if)\\s+[^，,。；;.!！？?\\r\\n]{1,60}", Pattern.CASE_INSENSITIVE);
    private final JdbcTemplate db;

    public CourseComparisonService(JdbcTemplate db) {
        this.db = db;
    }

    record Snapshot(String id, String title, long version, long revision, long durationMs) {}
    record Segment(long id, String videoId, long version, long startMs, long endMs, String type,
            String origin, String precision, String text) {}
    private record Hit(Segment segment, int score) {}
    public record Citation(long segment_id, long start_ms, long end_ms, String source_type, String origin,
            String time_precision, String quote, List<String> conditional_markers) {}
    public record Side(String video_id, String title, long source_version, long evidence_revision,
            boolean evidence_gap, List<Citation> citations) {}
    public record Conditions(List<String> left, List<String> right) {}
    public record Comparison(String topic, String comparison_status, boolean comparable,
            boolean has_condition_difference, Conditions condition_contrast, Side left, Side right, String disclaimer) {}

    public Comparison compareCourses(long ownerId, String leftVideoId, String rightVideoId, String topic,
            @Nullable Long expectedLeftVersion, @Nullable Long expectedRightVersion) {
        if (ownerId <= 0) throw ApiError.unauthorized();
        if (leftVideoId == null || rightVideoId == null || !VIDEO_ID.matcher(leftVideoId).matches()
                || !VIDEO_ID.matcher(rightVideoId).matches() || leftVideoId.equalsIgnoreCase(rightVideoId)
                || topic == null || topic.codePointCount(0, topic.length()) > 120 || normalize(topic).isBlank()
                || topic.codePoints().anyMatch(Character::isISOControl)) {
            throw ApiError.bad("BAD_REQUEST");
        }
        Snapshot left = published(leftVideoId);
        Snapshot right = published(rightVideoId);
        requireVersion(left, expectedLeftVersion);
        requireVersion(right, expectedRightVersion);
        String query = topic.strip();
        Comparison result = contrast(query, retrieve(left, query), retrieve(right, query));
        recheck(left, right);
        return result;
    }

    private Snapshot published(String id) {
        var rows = db.query("SELECT id,title,status,source_version,evidence_revision,duration_ms "
                        + "FROM pf_public_video WHERE id=? AND status='PUBLISHED'",
                (rs, index) -> new Snapshot(rs.getString("id"), rs.getString("title"), rs.getLong("source_version"),
                        rs.getLong("evidence_revision"), rs.getLong("duration_ms")), id);
        if (rows.size() != 1 || !id.equals(rows.getFirst().id())) throw ApiError.missing();
        return rows.getFirst();
    }

    private static void requireVersion(Snapshot snapshot, @Nullable Long expected) {
        if (expected != null && expected != snapshot.version()) throw ApiError.conflict("VIDEO_VERSION_CHANGED");
    }

    private void recheck(Snapshot left, Snapshot right) {
        var rows = db.query("SELECT id,source_version,evidence_revision FROM pf_public_video "
                        + "WHERE id IN (?,?) AND status='PUBLISHED' ORDER BY id FOR SHARE",
                (rs, index) -> new CompanionEvidence.Video(rs.getString(1), rs.getLong(2), rs.getLong(3)),
                left.id(), right.id());
        if (rows.size() != 2) throw ApiError.missing();
        for (var current : rows) {
            Snapshot old = current.id().equals(left.id()) ? left : right;
            if (!current.id().equals(old.id())) throw ApiError.missing();
            requireVersion(old, current.version());
            if (old.revision() != current.revision()) throw ApiError.conflict("SOURCE_REVISION_CHANGED");
        }
    }

    private Side retrieve(Snapshot snapshot, String topic) {
        String sql = "SELECT id,video_id,source_version,start_ms,end_ms,source_type,origin,time_precision,text_content "
                + "FROM pf_video_segment WHERE video_id=? AND source_version=? AND " + VideoSegmentOrigin.QUOTABLE_SQL;
        try (Stream<Segment> rows = db.queryForStream(sql, (rs, i) -> new Segment(rs.getLong(1), rs.getString(2),
                rs.getLong(3), rs.getLong(4), rs.getLong(5), rs.getString(6), rs.getString(7), rs.getString(8),
                rs.getString(9)), snapshot.id(), snapshot.version())) {
            return select(snapshot, topic, rows);
        }
    }

    static Side select(Snapshot snapshot, String topic, Stream<Segment> rows) {
        String normalized = normalize(topic);
        Pattern phrase = termPattern(normalized);
        List<Pattern> terms = LexicalTokenizer.extractQueryTokens(normalized, 60).stream()
                .map(CourseComparisonService::termPattern).toList();
        List<Citation> citations = rows.filter(s -> snapshot.id().equals(s.videoId()) && s.version() == snapshot.version()
                        && s.startMs() >= 0 && s.startMs() < snapshot.durationMs() && s.endMs() >= s.startMs()
                        && !s.text().isBlank() && VideoSegmentOrigin.canQuote(s.type(), s.origin()))
                .map(s -> new Hit(s, relevance(normalize(s.text()), phrase, terms)))
                .filter(hit -> hit.score() > 0)
                .sorted(Comparator.comparingInt(Hit::score).reversed().thenComparingLong(h -> h.segment().startMs())
                        .thenComparingLong(h -> h.segment().id()))
                .limit(3).map(hit -> citation(hit.segment())).toList();
        return new Side(snapshot.id(), snapshot.title(), snapshot.version(), snapshot.revision(), citations.isEmpty(), citations);
    }

    private static String normalize(String text) {
        return Normalizer.normalize(text, Normalizer.Form.NFKC).toLowerCase(Locale.ROOT);
    }

    private static Pattern termPattern(String term) {
        // 英文标识符可与汉字相邻，但 Java 不命中 JavaScript。
        String prefix = isIdentifierChar(term.charAt(0)) ? "(?<![a-z0-9_])" : "";
        String suffix = isIdentifierChar(term.charAt(term.length() - 1)) ? "(?![a-z0-9_])" : "";
        return Pattern.compile(prefix + Pattern.quote(term) + suffix);
    }

    private static boolean isIdentifierChar(char ch) {
        return ch >= 'a' && ch <= 'z' || ch >= '0' && ch <= '9' || ch == '_';
    }

    private static int relevance(String text, Pattern phrase, List<Pattern> terms) {
        if (phrase.matcher(text).find()) return 2;
        // 单独出现技术名不足以证明该课涉及复合主题，例如只出现 Redis 不能支撑故障切换。
        return !terms.isEmpty() && terms.stream().allMatch(term -> term.matcher(text).find()) ? 1 : 0;
    }

    private static Citation citation(Segment segment) {
        var markers = CONDITIONS.matcher(segment.text()).results().map(MatchResult::group).map(String::strip)
                .distinct().toList();
        return new Citation(segment.id(), segment.startMs(), segment.endMs(), segment.type(),
                VideoSegmentOrigin.wire(segment.origin()), VideoSegmentOrigin.resolveTimePrecision(segment.origin(), segment.precision()),
                segment.text(), markers);
    }

    private static List<String> markers(Side side) {
        return side.citations().stream().flatMap(c -> c.conditional_markers().stream()).distinct().sorted().toList();
    }

    static Comparison contrast(String topic, Side left, Side right) {
        String status;
        String explanation;
        if (left.evidence_gap() && right.evidence_gap()) {
            status = "BOTH_EVIDENCE_GAP";
            explanation = "两侧课程均未检索到该主题原文，暂不作结论对比。";
        } else if (left.evidence_gap()) {
            status = "LEFT_EVIDENCE_GAP";
            explanation = "左侧课程未检索到该主题原文，暂不作强行结论对比。";
        } else if (right.evidence_gap()) {
            status = "RIGHT_EVIDENCE_GAP";
            explanation = "右侧课程未检索到该主题原文，暂不作强行结论对比。";
        } else {
            status = "BOTH_GROUNDED";
            explanation = "条件短语按字面提取，请结合时间码查看上下文。";
        }
        boolean comparable = !left.evidence_gap() && !right.evidence_gap();
        Conditions conditions = new Conditions(markers(left), markers(right));
        boolean differs = comparable && !conditions.left().equals(conditions.right());
        return new Comparison(topic, status, comparable, differs, conditions, left, right, "仅依据课程原文片段。" + explanation);
    }
}
