package dev.pitayaflow.backend;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.pitayaflow.backend.resilience.QueueAdmissionService;
import dev.pitayaflow.backend.retrieval.VideoIndexRepairService;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

@Service
final class JobService {
    private static final Logger log=LoggerFactory.getLogger(JobService.class);
    private final JdbcTemplate db;
    private final TransactionTemplate transaction;
    private final MediaService media;
    private final ObjectStore objects;
    private final Probe probe;
    private final ProbeTempFiles tempFiles;
    private final JobLease leases;
    private final AgentService agents;
    private final TranscriptService transcripts;
    private final QuestionReviewService reviews;
    private final PolicySnapshots policies;
    private final ObjectMapper mapper;
    /** PF-LV-10: VIDEO_ASR jobs (subject_kind PUBLIC_VIDEO); null only in tests that never run one. */
    private final PublicVideoNarration narrations;
    /** PF-LV-13: VIDEO_QA jobs (subject_kind PUBLIC_VIDEO, a PUBLISHED video); null only in tests that never run one. */
    private final VideoQaService videoQa;
    @Nullable
    private final VideoIndexRepairService videoIndexRepair;
    private final boolean mqEnabled;
    @Autowired(required = false)
    @Nullable
    private QueueAdmissionService queueAdmission;
    JobService(JdbcTemplate db, TransactionTemplate transaction, MediaService media, ObjectStore objects, Probe probe, ObjectMapper mapper, ProbeTempFiles tempFiles, JobLease leases, AgentService agents, TranscriptService transcripts, QuestionReviewService reviews, PolicySnapshots policies) {
        this(db,transaction,media,objects,probe,mapper,tempFiles,leases,agents,transcripts,reviews,policies,null,null,false,null);
    }
    JobService(JdbcTemplate db, TransactionTemplate transaction, MediaService media, ObjectStore objects, Probe probe, ObjectMapper mapper, ProbeTempFiles tempFiles, JobLease leases, AgentService agents, TranscriptService transcripts, QuestionReviewService reviews, PolicySnapshots policies, PublicVideoNarration narrations) {
        this(db,transaction,media,objects,probe,mapper,tempFiles,leases,agents,transcripts,reviews,policies,narrations,null,false,null);
    }
    JobService(JdbcTemplate db, TransactionTemplate transaction, MediaService media, ObjectStore objects, Probe probe, ObjectMapper mapper, ProbeTempFiles tempFiles, JobLease leases, AgentService agents, TranscriptService transcripts, QuestionReviewService reviews, PolicySnapshots policies, PublicVideoNarration narrations, VideoQaService videoQa) {
        this(db,transaction,media,objects,probe,mapper,tempFiles,leases,agents,transcripts,reviews,policies,narrations,videoQa,false,null);
    }
    JobService(JdbcTemplate db, TransactionTemplate transaction, MediaService media, ObjectStore objects, Probe probe, ObjectMapper mapper, ProbeTempFiles tempFiles, JobLease leases, AgentService agents, TranscriptService transcripts, QuestionReviewService reviews, PolicySnapshots policies, PublicVideoNarration narrations, VideoQaService videoQa, boolean mqEnabled) {
        this(db,transaction,media,objects,probe,mapper,tempFiles,leases,agents,transcripts,reviews,policies,narrations,videoQa,mqEnabled,null);
    }
    @Autowired JobService(JdbcTemplate db, TransactionTemplate transaction, MediaService media, ObjectStore objects, Probe probe, ObjectMapper mapper, ProbeTempFiles tempFiles, JobLease leases, AgentService agents, TranscriptService transcripts, QuestionReviewService reviews, PolicySnapshots policies, PublicVideoNarration narrations, VideoQaService videoQa, @Value("${pf.mq.enabled:false}") boolean mqEnabled, @Nullable VideoIndexRepairService videoIndexRepair) {
        this.db=db; this.transaction=transaction; this.media=media; this.objects=objects; this.probe=probe; this.mapper=mapper; this.tempFiles=tempFiles; this.leases=leases; this.agents=agents;this.transcripts=transcripts;this.reviews=reviews;this.policies=policies;this.narrations=narrations;this.videoQa=videoQa;this.mqEnabled=mqEnabled;this.videoIndexRepair=videoIndexRepair;
        if (videoIndexRepair != null && policies != null) {
            videoIndexRepair.bindPolicyRecorder(policies::record);
        }
    }
    Map<String,Object> accept(long owner, String mediaId, String idem) {
        if (idem == null || !idem.matches("[A-Za-z0-9_-]{8,100}")) throw ApiError.bad("invalid idempotency key");
        try {
            return transaction.execute(status -> {
                if (queueAdmission != null) {
                    queueAdmission.lockLane("PROBE");
                }
                // Lock the media row so deletion cannot cross task admission.
                var rows = db.queryForList("SELECT id,content_version,content_sha256 FROM pf_media WHERE id=? AND owner_id=? AND status='ACTIVE' FOR UPDATE", mediaId, owner);
                if (rows.isEmpty()) throw ApiError.missing();
                long version = ((Number)rows.getFirst().get("content_version")).longValue();
                String digest = (String)rows.getFirst().get("content_sha256");
                var existing = db.queryForList("SELECT id,request_digest FROM pf_job WHERE owner_id=? AND operation='PROBE' AND media_id=? AND media_version=? AND idempotency_key=?", owner,mediaId,version,idem);
                if (!existing.isEmpty()) {
                    if (!digest.equals(existing.getFirst().get("request_digest"))) throw ApiError.conflict("idempotency key changed input");
                    if (queueAdmission != null) {
                        queueAdmission.admitOrReplay(owner, "PROBE", true, true);
                    }
                    return view((String)existing.getFirst().get("id"),owner);
                }
                if (queueAdmission != null) {
                    queueAdmission.admitOrReplay(owner, "PROBE", false, true);
                }
                String id = UUID.randomUUID().toString();
                db.update("INSERT INTO pf_job(id,owner_id,media_id,media_version,operation,idempotency_key,request_digest,status,deadline_at) VALUES(?,?,?,?,'PROBE',?,?,'QUEUED',DATE_ADD(NOW(3),INTERVAL 90 SECOND))",
                        id,owner,mediaId,version,idem,digest);
                policies.record(id);
                db.update("INSERT INTO pf_outbox(job_id) VALUES(?)",id);
                return view(id,owner);
            });
        } catch (DuplicateKeyException e) { throw ApiError.conflict("concurrent idempotency request"); }
    }
    Map<String,Object> view(String id,long owner) {
        var rows = db.queryForList("SELECT j.id,j.media_id,j.media_version,j.status,j.cancel_requested,j.epoch,j.result_json,j.failure_code,m.status AS media_status FROM pf_job j JOIN pf_media m ON m.id=j.media_id WHERE j.id=? AND j.owner_id=? AND j.subject_kind='MEDIA'",id,owner);
        if (rows.isEmpty()) return videoView(id,owner);
        if (rows.size()!=1) throw ApiError.missing();
        var row=rows.getFirst();
        Map<String,Object> out=new java.util.LinkedHashMap<>();
        out.put("task_id",row.get("id")); out.put("media_id",row.get("media_id")); out.put("media_version",row.get("media_version"));
        out.put("status",row.get("status")); out.put("cancel_requested",row.get("cancel_requested")); out.put("epoch",row.get("epoch"));
        if ("ACTIVE".equals(row.get("media_status")) && row.get("result_json")!=null) try { out.put("result",mapper.readTree((String)row.get("result_json"))); } catch (Exception e) { throw new IllegalStateException(e); }
        if (row.get("failure_code")!=null) out.put("failure_code",row.get("failure_code"));
        return out;
    }
    /** PF-LV-10: a PUBLIC_VIDEO job, shaped for the video page; the interview shape above is unchanged. */
    private Map<String,Object> videoView(String id,long owner) {
        var rows=db.queryForList("SELECT j.id,j.media_id,j.media_version,j.operation,j.status,j.cancel_requested,j.epoch,j.result_json,j.failure_code, "
                + "v.status AS video_status, v.source_version AS current_source_version, v.evidence_revision AS current_evidence_revision, "
                + "CASE WHEN v.source_version=j.media_version AND v.status='DRAFT' AND v.owner_id=j.owner_id "
                + "THEN v.duration_ms END AS current_duration FROM pf_job j JOIN pf_public_video v ON v.id=j.media_id WHERE j.id=? AND j.owner_id=? AND j.subject_kind='PUBLIC_VIDEO'",id,owner);
        if (rows.size()!=1) throw ApiError.missing();
        var row=rows.getFirst();
        Map<String,Object> out=new java.util.LinkedHashMap<>();
        out.put("task_id",row.get("id")); out.put("subject_kind","PUBLIC_VIDEO"); out.put("operation",row.get("operation"));
        out.put("video_id",row.get("media_id")); out.put("source_version",row.get("media_version"));
        out.put("status",row.get("status")); out.put("cancel_requested",row.get("cancel_requested")); out.put("epoch",row.get("epoch"));
        String videoStatus = (String) row.get("video_status");
        boolean stale = "PUBLISHED".equals(videoStatus) && row.get("media_version") instanceof Number source
                && row.get("current_source_version") instanceof Number current && source.longValue() < current.longValue();
        if (row.get("failure_code") != null) {
            out.put("failure_code", row.get("failure_code"));
        }
        if (stale || "WITHDRAWN".equals(videoStatus)) {
            if (stale) {
                out.put("current_source_version", row.get("current_source_version"));
                out.put("source_version_stale", true);
            }
            out.put("video_status", videoStatus);
            out.put("result_withheld", true);
            out.put("content_unavailable_reason", stale ? "VIDEO_VERSION_CHANGED" : "VIDEO_WITHDRAWN");
            if (PublicVideoNarration.OPERATION.equals(row.get("operation"))) {
                out.put("captions_published", false);
            }
            return out;
        }
        if (row.get("result_json")!=null) try { out.put("result",mapper.readTree((String)row.get("result_json"))); } catch (Exception e) { throw new IllegalStateException(e); }
        if (narrations != null && PublicVideoNarration.OPERATION.equals(row.get("operation"))) {
            Long duration = row.get("current_duration") instanceof Number number ? number.longValue() : null;
            narrations.enrichTaskView(out, id, owner, duration);
        }
        if (VideoQaService.OPERATION.equals(row.get("operation"))) {
            // PF-LV-13: where the answer lives; the turn rows go away with a withdrawn video.
            var turns=db.queryForList("SELECT id,thread_id,turn_no FROM pf_video_qa_turn WHERE job_id=?",id);
            if (turns.size()==1) { out.put("thread_id",turns.getFirst().get("thread_id")); out.put("turn_id",turns.getFirst().get("id")); out.put("turn_no",turns.getFirst().get("turn_no")); }
        }
        return out;
    }
    void cancel(String id,long owner) {
        int updated = db.update("UPDATE pf_job SET cancel_requested=TRUE,failure_code=CASE WHEN status='QUEUED' THEN 'CANCELLED' ELSE failure_code END,status=CASE WHEN status='QUEUED' THEN 'CANCELLED' ELSE status END,updated_at=NOW(3) WHERE id=? AND owner_id=? AND status IN ('QUEUED','RUNNING')",id,owner);
        if (updated == 0) {
            view(id,owner); // distinguish absent from already terminal
        } else {
            db.update("UPDATE pf_outbox SET delivered_at=NOW(3) WHERE job_id=? AND delivered_at IS NULL", id);
        }
    }
    record RecoveryCandidate(String id, Instant createdAt) {}

    List<String> recoverable() {
        return recoverableAfter(null, null, 20);
    }

    List<String> recoverable(int limit) {
        return recoverableAfter(null, null, limit);
    }

    List<String> recoverableAfter(Instant afterCreatedAt, String afterId, int limit) {
        return recoverableCandidatesAfter(afterCreatedAt, afterId, limit).stream().map(RecoveryCandidate::id).toList();
    }

    List<RecoveryCandidate> recoverableCandidatesAfter(Instant afterCreatedAt, String afterId, int limit) {
        String mqGrace = mqEnabled ? " AND j.created_at < DATE_SUB(NOW(3), INTERVAL 15 SECOND)" : "";
        int safeLimit = Math.clamp(limit, 1, 1000);
        Instant cursor = afterCreatedAt == null ? Instant.EPOCH : afterCreatedAt;
        String cursorId = afterId == null ? "" : afterId;
        return db.query("""
                SELECT j.id,j.created_at FROM pf_job j
                WHERE (j.created_at, j.id) > (?, ?)
                  AND ((j.status='QUEUED'""" + mqGrace + """
                 AND NOT EXISTS (
                    SELECT 1 FROM pf_outbox active_claim WHERE active_claim.job_id=j.id
                    AND active_claim.claim_until > CURRENT_TIMESTAMP(3))
                 AND NOT EXISTS (
                    SELECT 1 FROM pf_outbox o WHERE o.job_id=j.id
                    AND (o.dead_lettered_at IS NOT NULL
                         OR (o.delivered_at IS NULL AND o.next_send_at > NOW(3)))
                    AND (o.claim_until IS NULL OR o.claim_until <= CURRENT_TIMESTAMP(3))))
                OR (j.status='RUNNING' AND j.lease_until<NOW(3)))
                ORDER BY j.created_at ASC, j.id ASC LIMIT ?
                """, (resultSet, rowNum) -> new RecoveryCandidate(
                        resultSet.getString("id"), resultSet.getTimestamp("created_at").toInstant()),
                java.sql.Timestamp.from(cursor), cursorId, safeLimit);
    }
    void expireTerminated() {
        db.update("UPDATE pf_job SET status='CANCELLED',failure_code='CANCELLED',lease_until=NULL,claim_token=NULL,updated_at=NOW(3) WHERE status='RUNNING' AND cancel_requested=TRUE AND lease_until<NOW(3)");
        db.update("UPDATE pf_job SET status='FAILED',failure_code='DEADLINE',lease_until=NULL,claim_token=NULL,updated_at=NOW(3) WHERE status IN ('QUEUED','RUNNING') AND deadline_at<NOW(3)");
    }
    void run(String id) {
        var operations=db.queryForList("SELECT operation FROM pf_job WHERE id=?",String.class,id);
        if(operations.size()!=1) return;
        switch (operations.getFirst()) {
            case "AGENT" -> { agents.run(id); return; }
            case "TRANSCRIBE" -> { transcripts.run(id); return; }
            case "REVIEW" -> { reviews.run(id); return; }
            case PublicVideoNarration.OPERATION -> { if(narrations!=null) narrations.run(id); return; }
            case VideoQaService.OPERATION -> { if(videoQa!=null) videoQa.run(id); return; }
            case VideoIndexRepairService.OPERATION -> { runVideoIndex(id); return; }
            case "PROBE" -> { /* continue below */ }
            default -> { return; }
        }
        JobLease.Claim claim=leases.claim(id);
        if (claim==null) return;
        Path temp=null;
        try {
            long started=System.nanoTime();
            temp=tempFiles.create();
            objects.copyTo(claim.objectKey(), temp, MediaService.MAX_CHUNKED_UPLOAD_BYTES);
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            try (InputStream in = Files.newInputStream(temp)) {
                byte[] buf = new byte[8192];
                for (int n; (n = in.read(buf)) != -1; ) digest.update(buf, 0, n);
            }
            String hash=HexFormat.of().formatHex(digest.digest());
            if (!hash.equals(claim.contentHash())) throw new IllegalStateException("media hash mismatch");
            Duration remaining=claim.remaining().minusNanos(System.nanoTime()-started);
            Map<String,Object> result=probe.inspect(temp,remaining,()->!leases.renew(claim));
            String json=mapper.writeValueAsString(Map.of("media_version",claim.mediaVersion(),"content_sha256",hash,"probe",result));
            leases.publishProbe(claim,json);
        } catch (Exception e) {
            log.warn("probe_failed task_id={} exception_type={} classification={}",id,e.getClass().getSimpleName(),
                    e instanceof ApiError ? ((ApiError)e).getReason() : "internal");
            leases.fail(claim);
        } finally { tempFiles.cleanup(temp,null); }
    }

    private void runVideoIndex(String id) {
        if (videoIndexRepair == null || leases == null) {
            return;
        }
        JobLease.Claim claim = leases.claim(id, JobLease.Subject.VIDEO_INDEX);
        if (claim == null) {
            return;
        }
        try {
            var rows = db.queryForList(
                    "SELECT j.media_id, j.owner_id, j.idempotency_key, v.evidence_revision "
                            + "FROM pf_job j JOIN pf_public_video v ON v.id=j.media_id "
                            + "WHERE j.id=? AND j.operation='VIDEO_INDEX' AND j.subject_kind='PUBLIC_VIDEO'",
                    id);
            if (rows.size() != 1) {
                leases.fail(claim, "VIDEO_VERSION_CHANGED", JobLease.Subject.VIDEO_INDEX);
                return;
            }
            Map<String, Object> row = rows.getFirst();
            String videoId = String.valueOf(row.get("media_id"));
            long ownerId = ((Number) row.get("owner_id")).longValue();
            long currentEvidenceRev = ((Number) row.getOrDefault("evidence_revision", 1L)).longValue();
            long expectedEvidenceRev = videoIndexRepair.extractExpectedEvidenceRevision(
                    row.get("idempotency_key") == null ? null : String.valueOf(row.get("idempotency_key")),
                    currentEvidenceRev);
            Runnable heartbeat = () -> {
                if (!leases.renew(claim, JobLease.Subject.VIDEO_INDEX)) {
                    throw new IllegalStateException("video index lease lost");
                }
            };
            Map<String, Object> result = videoIndexRepair.executeRepairJob(
                    id,
                    videoId,
                    claim.mediaVersion(),
                    expectedEvidenceRev,
                    ownerId,
                    heartbeat,
                    () -> leases.renew(claim, JobLease.Subject.VIDEO_INDEX));
            if ("STALE_ABORTED".equals(result.get("status"))) {
                leases.fail(claim, "VIDEO_VERSION_CHANGED", JobLease.Subject.VIDEO_INDEX);
                return;
            }
            String json = mapper.writeValueAsString(result);
            if (!leases.publish(claim, json, JobLease.Subject.VIDEO_INDEX)) {
                leases.fail(claim, "VIDEO_VERSION_CHANGED", JobLease.Subject.VIDEO_INDEX);
            }
        } catch (Exception e) {
            log.warn("video_index_failed task_id={} exception_type={}", id, e.getClass().getSimpleName());
            leases.fail(claim, "VIDEO_INDEX_FAILED", JobLease.Subject.VIDEO_INDEX);
        }
    }
}
