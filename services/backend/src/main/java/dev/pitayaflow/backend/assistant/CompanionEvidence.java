package dev.pitayaflow.backend.assistant;

import dev.pitayaflow.backend.ApiError;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.lang.Nullable;
import org.springframework.jdbc.core.JdbcTemplate;

/** Bind answers to the evidence actually retrieved, including recommendations outside the active course. */
final class CompanionEvidence {
    private CompanionEvidence() {}

    record Video(String id, long version, long revision) {
        void describe(Map<String, Object> target) {
            target.put("video_id", id);
            target.put("source_version", version);
            target.put("evidence_revision", revision);
        }
    }

    @Nullable
    static Video freeze(@Nullable JdbcTemplate db, String id, @Nullable Long requested) {
        if (id.isEmpty()) return null;
        if (db == null) return new Video(id, requested == null ? 1 : requested, 1);
        var rows = db.queryForList(
                "SELECT source_version,evidence_revision FROM pf_public_video WHERE id=? AND status='PUBLISHED'", id);
        if (rows.size() != 1) return null;
        if (requested != null && requested != positive(rows.getFirst(), "source_version")) return null;
        return binding(id, rows.getFirst());
    }

    static Video binding(String id, Map<String, Object> source) {
        return new Video(id, positive(source, "source_version"), positive(source, "evidence_revision"));
    }

    private static long positive(Map<String, Object> row, String key) {
        if (!(row.get(key) instanceof Number n) || n.longValue() <= 0) throw ApiError.missing();
        return n.longValue();
    }

    /** Bound the number of database reads regardless of the number of turns being restored. */
    static void requireCurrent(@Nullable JdbcTemplate db, long ownerId, @Nullable Video bound, @Nullable String media,
            List<Map<String, Object>> citations) {
        if (db == null) return;
        Set<Video> videos = new HashSet<>();
        if (bound != null) videos.add(bound);
        List<Map<String, Object>> transcripts = new ArrayList<>();
        for (var cite : citations) {
            if ("COURSE_SEGMENT".equals(cite.get("source")) && cite.get("video_id") instanceof String videoId) {
                videos.add(binding(videoId, cite));
            } else if ("INTERVIEW_TRANSCRIPT".equals(cite.get("source")) && media != null && !media.isEmpty()
                    && media.equals(cite.get("media_id"))) {
                transcripts.add(cite);
            } else {
                throw ApiError.missing();
            }
        }
        if (!videos.isEmpty()) {
            var ids = videos.stream().map(Video::id).distinct().sorted().toList();
            String params = String.join(",", Collections.nCopies(ids.size(), "?"));
            var current = db.queryForList("SELECT id,source_version,evidence_revision FROM pf_public_video "
                    + "WHERE status='PUBLISHED' AND id IN (" + params + ") FOR SHARE", ids.toArray());
            for (var row : current) videos.remove(binding(String.valueOf(row.get("id")), row));
            if (!videos.isEmpty()) throw ApiError.missing();
        }
        if (media != null && !media.isEmpty()) {
            var rows = db.queryForList("SELECT m.content_version,t.current_revision FROM pf_media m "
                    + "LEFT JOIN pf_transcript_source t ON t.media_id=m.id AND t.media_version=m.content_version "
                    + "WHERE m.id=? AND m.owner_id=? AND m.status='ACTIVE' FOR SHARE", media, ownerId);
            if (rows.size() != 1) throw ApiError.missing();
            for (var cite : transcripts) {
                if (positive(cite, "media_version") != positive(rows.getFirst(), "content_version")
                        || positive(cite, "transcript_revision") != positive(rows.getFirst(), "current_revision")) {
                    throw ApiError.missing();
                }
            }
        }
    }
}
