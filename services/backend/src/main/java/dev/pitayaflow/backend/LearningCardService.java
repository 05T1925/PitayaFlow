package dev.pitayaflow.backend;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * PF-S5-01: viewer-private handwritten learning cards bound to a versioned,
 * currently-published public-video source segment. This service stores only
 * identifiers plus the viewer's own question/note; it never copies video bytes,
 * long source text, danmu, author feedback or private interview data. Source
 * availability (AVAILABLE / SOURCE_STALE) is recomputed on every read so a
 * withdrawn/replaced video cannot keep a stale object playable through a card.
 */
@Service
final class LearningCardService {
    private static final Set<String> SOURCE_KINDS = Set.of("VIDEO_SEGMENT", "COURSE_NOTE", "VIDEO_QA", "INTERVIEW_GAP");
    private static final String DUE = "(c.next_review_at IS NULL OR c.next_review_at <= NOW(3))";
    private static final String SELECT_CARD =
            "SELECT c.id, c.owner_id, c.video_id, c.source_version, c.segment_id, c.start_ms, c.end_ms, "
            + "c.question, c.note, c.current_revision, c.mastery_level, c.review_count, c.next_review_at, "
            + "c.source_kind, c.interview_media_id, c.interview_question_id, c.interview_gap_text, "
            + DUE + " AS is_due, v.title AS video_title "
            + "FROM pf_learning_card c "
            + "LEFT JOIN pf_public_video v ON v.id = c.video_id AND v.status = 'PUBLISHED' AND v.source_version = c.source_version ";
    private final JdbcTemplate db;
    private final PublicVideoService videos;
    private final TransactionTemplate transaction;

    LearningCardService(JdbcTemplate db, PublicVideoService videos, TransactionTemplate transaction) {
        this.db = db; this.videos = videos; this.transaction = transaction;
    }

    private record Card(String id, long ownerId, String videoId, long sourceVersion, long segmentId,
                        long startMs, long endMs, String question, String note, long revision,
                        int masteryLevel, int reviewCount, String nextReviewAt, String sourceKind,
                        String interviewMediaId, String interviewQuestionId, String interviewGapText,
                        boolean isDue, String videoTitle) {
        Map<String, Object> view(String availability) {
            var out = new java.util.LinkedHashMap<String, Object>();
            out.put("card_id", id);
            out.put("video_id", videoId);
            out.put("video_title", "AVAILABLE".equals(availability) ? videoTitle : null);
            out.put("source_version", sourceVersion);
            out.put("segment_id", segmentId);
            out.put("start_ms", startMs);
            out.put("end_ms", endMs);
            out.put("question", question);
            out.put("note", note);
            out.put("revision", revision);
            out.put("source_status", availability);
            out.put("source_availability", availability);
            out.put("mastery_level", masteryLevel);
            out.put("review_count", reviewCount);
            out.put("next_review_at", nextReviewAt);
            out.put("source_kind", sourceKind);
            out.put("interview_media_id", interviewMediaId);
            out.put("interview_question_id", interviewQuestionId);
            out.put("interview_gap_text", interviewGapText);
            out.put("is_due", isDue);
            return out;
        }
    }

    private Card row(java.sql.ResultSet rs) throws java.sql.SQLException {
        return new Card(rs.getString("id"), rs.getLong("owner_id"), rs.getString("video_id"),
                rs.getLong("source_version"), rs.getLong("segment_id"), rs.getLong("start_ms"),
                rs.getLong("end_ms"), rs.getString("question"), rs.getString("note"),
                rs.getLong("current_revision"), rs.getInt("mastery_level"), rs.getInt("review_count"),
                UtcTimestamps.format(rs.getTimestamp("next_review_at")),
                rs.getString("source_kind"), rs.getString("interview_media_id"),
                rs.getString("interview_question_id"), rs.getString("interview_gap_text"),
                rs.getBoolean("is_due"), rs.getString("video_title"));
    }

    // Dynamic source资格: only the current published version of the same video,
    // and the exact segment the card was created from, may be considered playable.
    private String availability(Card card) {
        var state = db.query(
                "SELECT v.status AS status, v.source_version AS version, " +
                " (SELECT COUNT(*) FROM pf_video_segment s WHERE s.id=? AND s.video_id=? AND s.source_version=? " +
                "   AND " + VideoSegmentOrigin.QUOTABLE_SQL + " AND s.start_ms=? AND s.end_ms=?) AS seg_ok " +
                "FROM pf_public_video v WHERE v.id=?",
                (rs, n) -> Map.of("status", rs.getString("status"), "version", rs.getLong("version"),
                        "seg_ok", rs.getInt("seg_ok")),
                card.segmentId(), card.videoId(), card.sourceVersion(), card.startMs(), card.endMs(), card.videoId());
        if (state.size() != 1) return "SOURCE_STALE";
        var s = state.getFirst();
        boolean ok = "PUBLISHED".equals(s.get("status"))
                && ((Number) s.get("version")).longValue() == card.sourceVersion()
                && ((Number) s.get("seg_ok")).intValue() == 1;
        return ok ? "AVAILABLE" : "SOURCE_STALE";
    }

    Map<String, Object> create(long owner, String videoId, long sourceVersion, long segmentId,
                               String question, String note) {
        return create(owner, videoId, sourceVersion, segmentId, question, note, null);
    }

    Map<String, Object> create(long owner, String videoId, long sourceVersion, long segmentId,
                               String question, String note, String sourceKind) {
        return create(owner, videoId, sourceVersion, segmentId, question, note, sourceKind, null, null, null);
    }

    Map<String, Object> create(long owner, String videoId, long sourceVersion, long segmentId,
                               String question, String note, String sourceKind, String interviewMediaId,
                               String interviewQuestionId, String interviewGapText) {
        validateText(question, note);
        String kind = sourceKind == null ? "VIDEO_SEGMENT" : sourceKind;
        if (!SOURCE_KINDS.contains(kind)) throw ApiError.bad("SOURCE_TYPE_INVALID");
        String cleanInterviewMediaId = blankToNull(interviewMediaId);
        String cleanInterviewQuestionId = blankToNull(interviewQuestionId);
        String cleanInterviewGapText = blankToNull(interviewGapText);
        validateInterviewLink(cleanInterviewQuestionId, cleanInterviewGapText);
        String id = UUID.randomUUID().toString();
        return transaction.execute(tx -> {
            // Lock the current video row so a concurrent publish/replace/withdraw
            // cannot slip between eligibility check and card insert.
            var vrows = db.queryForList(
                    "SELECT status, source_version, duration_ms FROM pf_public_video WHERE id=? FOR UPDATE", videoId);
            if (vrows.size() != 1) throw ApiError.missing();
            if (cleanInterviewMediaId != null) {
                Integer owned = db.queryForObject(
                        "SELECT COUNT(*) FROM pf_media WHERE id=? AND owner_id=? AND status='ACTIVE'",
                        Integer.class, cleanInterviewMediaId, owner);
                if (owned == null || owned != 1) throw ApiError.missing();
            }
            var v = vrows.getFirst();
            if (!"PUBLISHED".equals(v.get("status"))) throw ApiError.bad("video is not published");
            if (((Number) v.get("source_version")).longValue() != sourceVersion) {
                throw ApiError.conflict("video source version changed");
            }
            // The client supplies only a segment id; all binding fields come from
            // the current-version segment row inside the same transaction.
            var srows = db.queryForList(
                    "SELECT start_ms, end_ms, source_type, origin FROM pf_video_segment "
                            + "WHERE id=? AND video_id=? AND source_version=? AND " + VideoSegmentOrigin.QUOTABLE_SQL,
                    segmentId, videoId, sourceVersion);
            if (srows.size() != 1) throw ApiError.missing();
            var seg = srows.getFirst();
            if (!VideoSegmentOrigin.canQuote(
                    seg.get("source_type") == null ? null : String.valueOf(seg.get("source_type")),
                    seg.get("origin") == null ? null : String.valueOf(seg.get("origin")))) {
                throw ApiError.bad("source segment type is not citable");
            }
            long start = ((Number) seg.get("start_ms")).longValue();
            long end = ((Number) seg.get("end_ms")).longValue();
            long duration = ((Number) v.get("duration_ms")).longValue();
            if (start < 0 || end <= start || end > duration) throw ApiError.bad("invalid source range");
            db.update("INSERT INTO pf_learning_card(id,owner_id,video_id,source_version,segment_id,start_ms,end_ms,question,note,current_revision,source_kind,interview_media_id,interview_question_id,interview_gap_text) "
                            + "VALUES(?,?,?,?,?,?,?,?,?,1,?,?,?,?)",
                    id, owner, videoId, sourceVersion, segmentId, start, end, blankToNull(question), note.strip(), kind,
                    cleanInterviewMediaId, cleanInterviewQuestionId, cleanInterviewGapText);
            return Map.of("card_id", id, "source_status", "AVAILABLE", "revision", 1L, "source_kind", kind, "is_due", true);
        });
    }

    List<Map<String, Object>> list(long owner) {
        return list(owner, false);
    }

    List<Map<String, Object>> list(long owner, boolean dueOnly) {
        return list(owner, dueOnly, null, null);
    }

    List<Map<String, Object>> list(long owner, boolean dueOnly, String interviewMediaId, String interviewQuestionId) {
        String cleanMediaId = blankToNull(interviewMediaId);
        String cleanQuestionId = blankToNull(interviewQuestionId);
        if (cleanMediaId != null && cleanMediaId.length() > 64) {
            throw ApiError.bad("BAD_REQUEST");
        }
        if (cleanQuestionId != null && !cleanQuestionId.matches("[A-Za-z0-9_-]{1,64}")) {
            throw ApiError.bad("invalid question");
        }
        StringBuilder sql = new StringBuilder(SELECT_CARD).append("WHERE c.owner_id=?");
        List<Object> params = new java.util.ArrayList<>(3);
        params.add(owner);
        if (cleanMediaId != null) {
            sql.append(" AND c.interview_media_id=?");
            params.add(cleanMediaId);
        }
        if (cleanQuestionId != null) {
            sql.append(" AND c.interview_question_id=?");
            params.add(cleanQuestionId);
        }
        if (dueOnly) {
            sql.append(" AND ").append(DUE).append(" ORDER BY c.next_review_at, c.updated_at, c.id");
        } else {
            sql.append(" ORDER BY c.updated_at DESC, c.id DESC");
        }
        sql.append(" LIMIT 200");
        // Collect rows first so the outer ResultSet/connection closes before batch availability lookups
        // (avoids HikariCP dual-connection starvation deadlock and 200x N+1 queries).
        List<Card> cards = db.query(sql.toString(), (rs, n) -> row(rs), params.toArray());
        if (cards.isEmpty()) {
            return List.of();
        }
        Map<String, String> availabilities = batchAvailability(cards);
        List<Map<String, Object>> views = new java.util.ArrayList<>(cards.size());
        for (Card c : cards) {
            views.add(c.view(availabilities.getOrDefault(c.id(), "SOURCE_STALE")));
        }
        return views;
    }

    private Map<String, String> batchAvailability(List<Card> cards) {
        List<String> videoIds = cards.stream().map(Card::videoId).distinct().toList();
        List<Long> segmentIds = cards.stream().map(Card::segmentId).distinct().toList();
        Map<String, Long> publishedVersions = new java.util.HashMap<>();
        String videoIn = String.join(",", java.util.Collections.nCopies(videoIds.size(), "?"));
        db.query("SELECT id, status, source_version FROM pf_public_video WHERE id IN (" + videoIn + ")",
                rs -> {
                    if ("PUBLISHED".equals(rs.getString("status"))) {
                        publishedVersions.put(rs.getString("id"), rs.getLong("source_version"));
                    }
                }, videoIds.toArray());
        record SegKey(long id, String videoId, long sourceVersion, long startMs, long endMs) {}
        java.util.Set<SegKey> liveSegments = new java.util.HashSet<>();
        if (!publishedVersions.isEmpty()) {
            String segIn = String.join(",", java.util.Collections.nCopies(segmentIds.size(), "?"));
            db.query("SELECT id, video_id, source_version, start_ms, end_ms FROM pf_video_segment "
                            + "WHERE id IN (" + segIn + ") AND " + VideoSegmentOrigin.QUOTABLE_SQL,
                    rs -> {
                        liveSegments.add(new SegKey(rs.getLong("id"), rs.getString("video_id"),
                                rs.getLong("source_version"), rs.getLong("start_ms"), rs.getLong("end_ms")));
                    },
                    segmentIds.toArray());
        }
        Map<String, String> result = new java.util.HashMap<>(cards.size());
        for (Card c : cards) {
            Long liveVersion = publishedVersions.get(c.videoId());
            boolean ok = liveVersion != null && liveVersion == c.sourceVersion()
                    && liveSegments.contains(new SegKey(c.segmentId(), c.videoId(), c.sourceVersion(), c.startMs(), c.endMs()));
            result.put(c.id(), ok ? "AVAILABLE" : "SOURCE_STALE");
        }
        return result;
    }

    private Card ownedCard(long owner, String cardId) {
        var rows = db.query(SELECT_CARD + "WHERE c.id=? AND c.owner_id=?", (rs, n) -> row(rs), cardId, owner);
        if (rows.size() != 1) {
            throw ApiError.missing();
        }
        return rows.getFirst();
    }

    Map<String, Object> detail(long owner, String cardId) {
        Card c = ownedCard(owner, cardId);
        return c.view(availability(c));
    }

    Map<String, Object> revise(long owner, String cardId, long expectedRevision, String question, String note) {
        validateText(question, note);
        return transaction.execute(tx -> {
            var rows = db.queryForList("SELECT current_revision FROM pf_learning_card WHERE id=? AND owner_id=? FOR UPDATE", cardId, owner);
            if (rows.size() != 1) throw ApiError.missing();
            long current = ((Number) rows.getFirst().get("current_revision")).longValue();
            if (current != expectedRevision) throw ApiError.conflict("learning card revision changed");
            db.update("UPDATE pf_learning_card SET question=?,note=?,current_revision=current_revision+1 WHERE id=? AND owner_id=?",
                    blankToNull(question), note.strip(), cardId, owner);
            return Map.of("card_id", cardId, "revision", current + 1);
        });
    }

    void delete(long owner, String cardId) {
        if (db.update("DELETE FROM pf_learning_card WHERE id=? AND owner_id=?", cardId, owner) != 1) {
            throw ApiError.missing();
        }
    }

    /**
     * Record a spaced-review verdict ({@code AGAIN}, {@code GOOD}, {@code EASY}) using DB UTC clock
     * ({@code NOW(3)}) so mastery progression and next-review reminders stay deterministic across nodes.
     */
    Map<String, Object> recordReview(long owner, String cardId, String verdict) {
        String clean = verdict == null ? "" : verdict.trim().toUpperCase(java.util.Locale.ROOT);
        return transaction.execute(tx -> {
            var rows = db.queryForList("SELECT mastery_level, review_count FROM pf_learning_card WHERE id=? AND owner_id=? FOR UPDATE",
                    cardId, owner);
            if (rows.isEmpty()) throw ApiError.missing();
            int currentMastery = ((Number) rows.getFirst().get("mastery_level")).intValue();
            int count = ((Number) rows.getFirst().get("review_count")).intValue();
            var next = nextReview(currentMastery, clean);
            db.update("UPDATE pf_learning_card SET mastery_level=?, review_count=?, "
                            + "next_review_at=DATE_ADD(NOW(3), INTERVAL ? DAY), updated_at=NOW(3) WHERE id=? AND owner_id=?",
                    next.masteryLevel(), count + 1, next.intervalDays(), cardId, owner);
            return detail(owner, cardId);
        });
    }

    record ReviewSchedule(int masteryLevel, int intervalDays) {}

    static ReviewSchedule nextReview(int currentMastery, String verdict) {
        return switch (verdict) {
            case "AGAIN" -> new ReviewSchedule(0, 1);
            case "GOOD" -> {
                int mastery = Math.min(2, currentMastery + 1);
                yield new ReviewSchedule(mastery, mastery == 1 ? 3 : 7);
            }
            case "EASY" -> new ReviewSchedule(2, currentMastery >= 2 ? 14 : 7);
            default -> throw ApiError.bad("review verdict must be AGAIN, GOOD or EASY");
        };
    }

    /**
     * Re-validate source eligibility at the moment the viewer asks to return to
     * the clip. Returns the play URL only when the card's exact version+segment
     * is still current and published; otherwise SOURCE_STALE with no URL. The
     * play endpoint itself carries sourceVersion (see PublicVideoController.play)
     * so a check-then-play race cannot land on a replaced object.
     */
    Map<String, Object> source(long owner, String cardId) {
        Card c = ownedCard(owner, cardId);
        String availability = availability(c);
        var out = new java.util.LinkedHashMap<String, Object>();
        out.put("card_id", cardId);
        out.put("source_status", availability);
        if ("AVAILABLE".equals(availability)) {
            out.put("play_url", "/api/v1/videos/" + c.videoId + "/play?sourceVersion=" + c.sourceVersion);
            out.put("source_version", c.sourceVersion);
            out.put("start_ms", c.startMs);
        }
        // SOURCE_STALE intentionally omits play_url, old text and object key;
        // the viewer's private note remains readable via detail().
        return out;
    }

    private static void validateText(String question, String note) {
        if (note == null || note.isBlank() || note.strip().length() > 4000) throw ApiError.bad("invalid note");
        if (question != null && question.strip().length() > 500) throw ApiError.bad("invalid question");
    }
    private static void validateInterviewLink(String questionId, String gapText) {
        if (questionId != null && !questionId.matches("[A-Za-z0-9_-]{1,64}")) {
            throw ApiError.bad("invalid question");
        }
        if (gapText != null && gapText.length() > 500) throw ApiError.bad("invalid note");
    }
    private static String blankToNull(String s) {
        return (s == null || s.isBlank()) ? null : s.strip();
    }
}
