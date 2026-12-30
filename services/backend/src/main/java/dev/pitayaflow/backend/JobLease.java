package dev.pitayaflow.backend;

import java.time.Duration;
import java.util.UUID;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.beans.factory.annotation.Autowired;

/** A claim token is bound in the same UPDATE that increments epoch; no later worker can lend its epoch. */
@Component
final class JobLease {
    record Claim(String taskId,long epoch,String token,String objectKey,String contentHash,long mediaVersion,Duration remaining) {}
    /**
     * PF-LV-10: what pf_job.media_id points at (V18 pf_job.subject_kind). Each subject has its own six
     * complete statements; the interview (MEDIA) ones are the pre-V18 statements plus the subject filter,
     * the PUBLIC_VIDEO ones join pf_public_video and require DRAFT at the job's source_version. Every other
     * condition (cancel flag, deadline, epoch + token, lease) is identical between the two.
     *
     * <p>PF-LV-13: VIDEO_QA is a third, complete group for the learner's question on a PUBLISHED video at
     * the job's source_version; MEDIA and PUBLIC_VIDEO are unchanged. Its cancel branch is the owner's
     * cancel only, and its fail branch records why the subject moved: a republished version is
     * VIDEO_VERSION_CHANGED, a withdrawn video VIDEO_WITHDRAWN, otherwise the worker's code.
     */
    enum Subject {
        MEDIA(new Statements(
            "UPDATE pf_job j JOIN pf_media m ON m.id=j.media_id SET j.status='RUNNING',j.epoch=j.epoch+1,j.claim_token=?,j.lease_until=DATE_ADD(NOW(3),INTERVAL 30 SECOND),j.updated_at=NOW(3) WHERE j.id=? AND j.cancel_requested=FALSE AND j.deadline_at>NOW(3) AND (j.status='QUEUED' OR (j.status='RUNNING' AND j.lease_until<NOW(3))) AND m.status='ACTIVE' AND m.content_version=j.media_version AND j.subject_kind='MEDIA'",
            "SELECT j.epoch,TIMESTAMPDIFF(MICROSECOND,NOW(3),j.deadline_at) AS remaining_micros,j.media_version,m.object_key,m.content_sha256 FROM pf_job j JOIN pf_media m ON m.id=j.media_id WHERE j.id=? AND j.claim_token=? AND j.status='RUNNING' AND j.lease_until>NOW(3) AND j.deadline_at>NOW(3) AND j.cancel_requested=FALSE AND m.status='ACTIVE' AND m.content_version=j.media_version AND j.subject_kind='MEDIA'",
            "UPDATE pf_job j JOIN pf_media m ON m.id=j.media_id SET j.lease_until=DATE_ADD(NOW(3),INTERVAL 30 SECOND) WHERE j.id=? AND j.epoch=? AND j.claim_token=? AND j.status='RUNNING' AND j.lease_until>NOW(3) AND j.deadline_at>NOW(3) AND j.cancel_requested=FALSE AND m.status='ACTIVE' AND m.content_version=j.media_version AND j.subject_kind='MEDIA'",
            "UPDATE pf_job j JOIN pf_media m ON m.id=j.media_id SET j.status='SUCCEEDED',j.result_json=?,j.lease_until=NULL,j.claim_token=NULL,j.updated_at=NOW(3) WHERE j.id=? AND j.epoch=? AND j.claim_token=? AND j.status='RUNNING' AND j.lease_until>NOW(3) AND j.deadline_at>NOW(3) AND j.cancel_requested=FALSE AND m.status='ACTIVE' AND m.content_version=j.media_version AND j.subject_kind='MEDIA'",
            "UPDATE pf_job j JOIN pf_media m ON m.id=j.media_id SET j.status='CANCELLED',j.failure_code='CANCELLED',j.lease_until=NULL,j.claim_token=NULL,j.updated_at=NOW(3) WHERE j.id=? AND j.epoch=? AND j.claim_token=? AND j.status='RUNNING' AND j.lease_until>NOW(3) AND j.deadline_at>NOW(3) AND (j.cancel_requested=TRUE OR m.status<>'ACTIVE' OR m.content_version<>j.media_version) AND j.subject_kind='MEDIA'",
            "UPDATE pf_job j JOIN pf_media m ON m.id=j.media_id SET j.status='FAILED',j.failure_code=?,j.lease_until=NULL,j.claim_token=NULL,j.updated_at=NOW(3) WHERE j.id=? AND j.epoch=? AND j.claim_token=? AND j.status='RUNNING' AND j.lease_until>NOW(3) AND j.deadline_at>NOW(3) AND j.cancel_requested=FALSE AND m.status='ACTIVE' AND m.content_version=j.media_version AND j.subject_kind='MEDIA'")),
        PUBLIC_VIDEO(new Statements(
            "UPDATE pf_job j JOIN pf_public_video v ON v.id=j.media_id SET j.status='RUNNING',j.epoch=j.epoch+1,j.claim_token=?,j.lease_until=DATE_ADD(NOW(3),INTERVAL 30 SECOND),j.updated_at=NOW(3) WHERE j.id=? AND j.cancel_requested=FALSE AND j.deadline_at>NOW(3) AND (j.status='QUEUED' OR (j.status='RUNNING' AND j.lease_until<NOW(3))) AND v.status='DRAFT' AND v.source_version=j.media_version AND j.subject_kind='PUBLIC_VIDEO'",
            "SELECT j.epoch,TIMESTAMPDIFF(MICROSECOND,NOW(3),j.deadline_at) AS remaining_micros,j.media_version,v.object_key,v.content_sha256 FROM pf_job j JOIN pf_public_video v ON v.id=j.media_id WHERE j.id=? AND j.claim_token=? AND j.status='RUNNING' AND j.lease_until>NOW(3) AND j.deadline_at>NOW(3) AND j.cancel_requested=FALSE AND v.status='DRAFT' AND v.source_version=j.media_version AND j.subject_kind='PUBLIC_VIDEO'",
            "UPDATE pf_job j JOIN pf_public_video v ON v.id=j.media_id SET j.lease_until=DATE_ADD(NOW(3),INTERVAL 30 SECOND) WHERE j.id=? AND j.epoch=? AND j.claim_token=? AND j.status='RUNNING' AND j.lease_until>NOW(3) AND j.deadline_at>NOW(3) AND j.cancel_requested=FALSE AND v.status='DRAFT' AND v.source_version=j.media_version AND j.subject_kind='PUBLIC_VIDEO'",
            "UPDATE pf_job j JOIN pf_public_video v ON v.id=j.media_id SET j.status='SUCCEEDED',j.result_json=?,j.lease_until=NULL,j.claim_token=NULL,j.updated_at=NOW(3) WHERE j.id=? AND j.epoch=? AND j.claim_token=? AND j.status='RUNNING' AND j.lease_until>NOW(3) AND j.deadline_at>NOW(3) AND j.cancel_requested=FALSE AND v.status='DRAFT' AND v.source_version=j.media_version AND j.subject_kind='PUBLIC_VIDEO'",
            "UPDATE pf_job j JOIN pf_public_video v ON v.id=j.media_id SET j.status='CANCELLED',j.failure_code='CANCELLED',j.lease_until=NULL,j.claim_token=NULL,j.updated_at=NOW(3) WHERE j.id=? AND j.epoch=? AND j.claim_token=? AND j.status='RUNNING' AND j.lease_until>NOW(3) AND j.deadline_at>NOW(3) AND (j.cancel_requested=TRUE OR v.status<>'DRAFT' OR v.source_version<>j.media_version) AND j.subject_kind='PUBLIC_VIDEO'",
            "UPDATE pf_job j JOIN pf_public_video v ON v.id=j.media_id SET j.status='FAILED',j.failure_code=?,j.lease_until=NULL,j.claim_token=NULL,j.updated_at=NOW(3) WHERE j.id=? AND j.epoch=? AND j.claim_token=? AND j.status='RUNNING' AND j.lease_until>NOW(3) AND j.deadline_at>NOW(3) AND j.cancel_requested=FALSE AND v.status='DRAFT' AND v.source_version=j.media_version AND j.subject_kind='PUBLIC_VIDEO'")),
        VIDEO_QA(new Statements(
            "UPDATE pf_job j JOIN pf_public_video v ON v.id=j.media_id SET j.status='RUNNING',j.epoch=j.epoch+1,j.claim_token=?,j.lease_until=DATE_ADD(NOW(3),INTERVAL 30 SECOND),j.updated_at=NOW(3) WHERE j.id=? AND j.cancel_requested=FALSE AND j.deadline_at>NOW(3) AND (j.status='QUEUED' OR (j.status='RUNNING' AND j.lease_until<NOW(3))) AND v.status='PUBLISHED' AND v.source_version=j.media_version AND j.subject_kind='PUBLIC_VIDEO' AND j.operation='VIDEO_QA'",
            "SELECT j.epoch,TIMESTAMPDIFF(MICROSECOND,NOW(3),j.deadline_at) AS remaining_micros,j.media_version,v.object_key,v.content_sha256 FROM pf_job j JOIN pf_public_video v ON v.id=j.media_id WHERE j.id=? AND j.claim_token=? AND j.status='RUNNING' AND j.lease_until>NOW(3) AND j.deadline_at>NOW(3) AND j.cancel_requested=FALSE AND v.status='PUBLISHED' AND v.source_version=j.media_version AND j.subject_kind='PUBLIC_VIDEO' AND j.operation='VIDEO_QA'",
            "UPDATE pf_job j JOIN pf_public_video v ON v.id=j.media_id SET j.lease_until=DATE_ADD(NOW(3),INTERVAL 30 SECOND) WHERE j.id=? AND j.epoch=? AND j.claim_token=? AND j.status='RUNNING' AND j.lease_until>NOW(3) AND j.deadline_at>NOW(3) AND j.cancel_requested=FALSE AND v.status='PUBLISHED' AND v.source_version=j.media_version AND j.subject_kind='PUBLIC_VIDEO' AND j.operation='VIDEO_QA'",
            "UPDATE pf_job j JOIN pf_public_video v ON v.id=j.media_id SET j.status='SUCCEEDED',j.result_json=?,j.lease_until=NULL,j.claim_token=NULL,j.updated_at=NOW(3) WHERE j.id=? AND j.epoch=? AND j.claim_token=? AND j.status='RUNNING' AND j.lease_until>NOW(3) AND j.deadline_at>NOW(3) AND j.cancel_requested=FALSE AND v.status='PUBLISHED' AND v.source_version=j.media_version AND j.subject_kind='PUBLIC_VIDEO' AND j.operation='VIDEO_QA'",
            "UPDATE pf_job j JOIN pf_public_video v ON v.id=j.media_id SET j.status='CANCELLED',j.failure_code='CANCELLED',j.lease_until=NULL,j.claim_token=NULL,j.updated_at=NOW(3) WHERE j.id=? AND j.epoch=? AND j.claim_token=? AND j.status='RUNNING' AND j.lease_until>NOW(3) AND j.deadline_at>NOW(3) AND j.cancel_requested=TRUE AND j.subject_kind='PUBLIC_VIDEO' AND j.operation='VIDEO_QA'",
            "UPDATE pf_job j JOIN pf_public_video v ON v.id=j.media_id SET j.status='FAILED',j.failure_code=CASE WHEN v.status='PUBLISHED' AND v.source_version=j.media_version THEN ? WHEN v.status='WITHDRAWN' THEN 'VIDEO_WITHDRAWN' ELSE 'VIDEO_VERSION_CHANGED' END,j.lease_until=NULL,j.claim_token=NULL,j.updated_at=NOW(3) WHERE j.id=? AND j.epoch=? AND j.claim_token=? AND j.status='RUNNING' AND j.lease_until>NOW(3) AND j.deadline_at>NOW(3) AND j.cancel_requested=FALSE AND j.subject_kind='PUBLIC_VIDEO' AND j.operation='VIDEO_QA'")),
        VIDEO_INDEX(new Statements(
            "UPDATE pf_job j JOIN pf_public_video v ON v.id=j.media_id SET j.status='RUNNING',j.epoch=j.epoch+1,j.claim_token=?,j.lease_until=DATE_ADD(NOW(3),INTERVAL 30 SECOND),j.updated_at=NOW(3) WHERE j.id=? AND j.cancel_requested=FALSE AND j.deadline_at>NOW(3) AND (j.status='QUEUED' OR (j.status='RUNNING' AND j.lease_until<NOW(3))) AND v.status IN ('DRAFT','PUBLISHED') AND v.source_version=j.media_version AND j.subject_kind='PUBLIC_VIDEO' AND j.operation='VIDEO_INDEX'",
            "SELECT j.epoch,TIMESTAMPDIFF(MICROSECOND,NOW(3),j.deadline_at) AS remaining_micros,j.media_version,v.object_key,v.content_sha256 FROM pf_job j JOIN pf_public_video v ON v.id=j.media_id WHERE j.id=? AND j.claim_token=? AND j.status='RUNNING' AND j.lease_until>NOW(3) AND j.deadline_at>NOW(3) AND j.cancel_requested=FALSE AND v.status IN ('DRAFT','PUBLISHED') AND v.source_version=j.media_version AND j.subject_kind='PUBLIC_VIDEO' AND j.operation='VIDEO_INDEX'",
            "UPDATE pf_job j JOIN pf_public_video v ON v.id=j.media_id SET j.lease_until=DATE_ADD(NOW(3),INTERVAL 30 SECOND) WHERE j.id=? AND j.epoch=? AND j.claim_token=? AND j.status='RUNNING' AND j.lease_until>NOW(3) AND j.deadline_at>NOW(3) AND j.cancel_requested=FALSE AND v.status IN ('DRAFT','PUBLISHED') AND v.source_version=j.media_version AND j.subject_kind='PUBLIC_VIDEO' AND j.operation='VIDEO_INDEX'",
            "UPDATE pf_job j JOIN pf_public_video v ON v.id=j.media_id SET j.status='SUCCEEDED',j.result_json=?,j.lease_until=NULL,j.claim_token=NULL,j.updated_at=NOW(3) WHERE j.id=? AND j.epoch=? AND j.claim_token=? AND j.status='RUNNING' AND j.lease_until>NOW(3) AND j.deadline_at>NOW(3) AND j.cancel_requested=FALSE AND v.status IN ('DRAFT','PUBLISHED') AND v.source_version=j.media_version AND j.subject_kind='PUBLIC_VIDEO' AND j.operation='VIDEO_INDEX'",
            "UPDATE pf_job j JOIN pf_public_video v ON v.id=j.media_id SET j.status='CANCELLED',j.failure_code='CANCELLED',j.lease_until=NULL,j.claim_token=NULL,j.updated_at=NOW(3) WHERE j.id=? AND j.epoch=? AND j.claim_token=? AND j.status='RUNNING' AND j.lease_until>NOW(3) AND j.deadline_at>NOW(3) AND (j.cancel_requested=TRUE OR v.status NOT IN ('DRAFT','PUBLISHED') OR v.source_version<>j.media_version) AND j.subject_kind='PUBLIC_VIDEO' AND j.operation='VIDEO_INDEX'",
            "UPDATE pf_job j JOIN pf_public_video v ON v.id=j.media_id SET j.status='FAILED',j.failure_code=CASE WHEN v.status IN ('DRAFT','PUBLISHED') AND v.source_version=j.media_version THEN ? WHEN v.status='WITHDRAWN' THEN 'VIDEO_WITHDRAWN' ELSE 'VIDEO_VERSION_CHANGED' END,j.lease_until=NULL,j.claim_token=NULL,j.updated_at=NOW(3) WHERE j.id=? AND j.epoch=? AND j.claim_token=? AND j.status='RUNNING' AND j.lease_until>NOW(3) AND j.deadline_at>NOW(3) AND j.cancel_requested=FALSE AND j.subject_kind='PUBLIC_VIDEO' AND j.operation='VIDEO_INDEX'"));
        private final Statements sql;
        Subject(Statements sql){this.sql=sql;}
    }
    /** claim (UPDATE), claim read-back, renew, publish, cancel branch, fail branch. */
    private record Statements(String claim,String read,String renew,String publish,String cancel,String fail) {}
    private final JdbcTemplate db;
    private final PolicySnapshots policies;
    private final Runnable afterClaim;
    @Autowired JobLease(JdbcTemplate db,PolicySnapshots policies) { this(db,policies,()->{}); }
    JobLease(JdbcTemplate db) { this(db,defaultPolicies(db),()->{}); }
    JobLease(JdbcTemplate db,Runnable afterClaim) { this(db,defaultPolicies(db),afterClaim); }
    JobLease(JdbcTemplate db,PolicySnapshots policies,Runnable afterClaim) { this.db=db;this.policies=policies;this.afterClaim=afterClaim; }
    private static PolicySnapshots defaultPolicies(JdbcTemplate db) {
        return new PolicySnapshots(db,new ObjectMapper(),System.getenv().getOrDefault("PF_CONTRACTS_DIR","../../packages/contracts"));
    }
    Claim claim(String id) { return claim(id,Subject.MEDIA); }
    Claim claim(String id,Subject subject) {
        // The stored policy is re-verified before any state change; a tampered snapshot fails the
        // job with POLICY_SNAPSHOT_INVALID and the worker never sees a claim.
        if(!policies.allow(id)) return null;
        String token=UUID.randomUUID().toString();
        int changed=db.update(subject.sql.claim(),token,id);
        if (changed!=1) return null;
        afterClaim.run();
        // A later claim can rotate the token before this read. In that case this caller has lost ownership.
        var rows=db.queryForList(subject.sql.read(),id,token);
        if (rows.size()!=1) return null;
        var row=rows.getFirst();
        return new Claim(id,((Number)row.get("epoch")).longValue(),token,(String)row.get("object_key"),
                (String)row.get("content_sha256"),((Number)row.get("media_version")).longValue(),
                Duration.ofNanos(((Number)row.get("remaining_micros")).longValue()*1000L));
    }
    boolean renew(Claim claim) { return renew(claim,Subject.MEDIA); }
    boolean renew(Claim claim,Subject subject) {
        return db.update(subject.sql.renew(),claim.taskId(),claim.epoch(),claim.token())==1;
    }
    boolean publishProbe(Claim claim,String json) { return publish(claim,json,Subject.MEDIA); }
    boolean publish(Claim claim,String json,Subject subject) {
        return db.update(subject.sql.publish(),json,claim.taskId(),claim.epoch(),claim.token())==1;
    }
    boolean fail(Claim claim) { return fail(claim,"PROBE_FAILED"); }
    boolean fail(Claim claim,String code) { return fail(claim,code,Subject.MEDIA); }
    boolean fail(Claim claim,String code,Subject subject) {
        int changed = cancelBranch(claim,subject);
        if (changed == 0) changed = failBranch(claim,code,subject);
        return changed > 0;
    }
    /** Cancel branch: the owner asked to cancel, or the subject left its claimable state. */
    int cancelBranch(Claim claim,Subject subject) {
        return db.update(subject.sql.cancel(),claim.taskId(),claim.epoch(),claim.token());
    }
    /** Fail branch: the subject is still the claimed one; record the worker's failure code. */
    int failBranch(Claim claim,String code,Subject subject) {
        return db.update(subject.sql.fail(),code,claim.taskId(),claim.epoch(),claim.token());
    }
}
