package dev.pitayaflow.backend;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.pitayaflow.backend.evidence.AnalysisModeRouter;
import dev.pitayaflow.backend.narration.PipelineCheckpointStore;
import dev.pitayaflow.backend.narration.SegmentedNarrationPlanner;
import dev.pitayaflow.backend.resilience.QueueAdmissionService;
import dev.pitayaflow.backend.resilience.QuotaGuardService;
import dev.pitayaflow.backend.resilience.DurableCallLedgerService;
import dev.pitayaflow.backend.retrieval.LocalHybridVectorRetriever;
import dev.pitayaflow.backend.retrieval.RetrievalPort;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Semaphore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * PF-LV-10: author-triggered narration transcription of a public-video draft.
 *
 * <p>The job is an ordinary pf_job (operation VIDEO_ASR, subject_kind PUBLIC_VIDEO, media_id = video id,
 * media_version = source_version) and reuses the interview chain's lease, policy snapshot, outbox,
 * {@link AudioExtract} and {@link DeepgramAsr}. The object is streamed to a temp file with
 * {@link ObjectStore#copyTo} and its sha256 is streamed from that file; {@code ObjectStore.get} is never used.
 *
 * <p>Results land in one transaction that locks the video row, then the job row, and re-checks the claim
 * (status, epoch, token, cancel flag, lease, deadline) and the subject (DRAFT at the claimed version).
 * A replaced version fails the job with VIDEO_VERSION_CHANGED, a published/withdrawn one with
 * VIDEO_STATE_CHANGED, a lost claim writes nothing. The transaction never touches pf_video_stats
 * (S3-03 R3: paths that touch the stats row lock it before the video row).
 */
@Service
final class PublicVideoNarration {
    private static final Logger log=LoggerFactory.getLogger(PublicVideoNarration.class);
    static final String OPERATION="VIDEO_ASR";
    static final String MODALITY="NARRATION",COVERAGE_KEY="audio-0";
    static final int MAX_UNIT_CHARS=600;
    static final String VERSION_CHANGED="VIDEO_VERSION_CHANGED",STATE_CHANGED="VIDEO_STATE_CHANGED";
    private static final JobLease.Subject SUBJECT=JobLease.Subject.PUBLIC_VIDEO;
    record Unit(String key,long startMs,long endMs,String text) {}
    private enum Outcome {COMMITTED,REFUSED,LEASE_LOST}
    private final JdbcTemplate db;private final TransactionTemplate tx;private final ObjectStore objects;private final Probe probe;
    private final ProbeTempFiles temps;private final JobLease leases;private final DeepgramAsr asr;private final ObjectMapper mapper;
    private final PolicySnapshots policies;private final String ffmpeg;private final Runnable beforeCommit;
    @Nullable private final QueueAdmissionService queueAdmission;@Nullable private final QuotaGuardService quotaGuard;
    @Nullable private final LocalHybridVectorRetriever vectorRetriever;
    @Nullable private final DurableCallLedgerService ledger;
    @Nullable private final SegmentedNarrationPlanner segmentedPlanner;
    @Nullable private final PipelineCheckpointStore checkpointStore;
    private final boolean segmentedCourseEnabled;
    private static final TypeReference<List<SegmentedNarrationPlanner.TimedUtterance>> UTTERANCE_LIST_TYPE = new TypeReference<>() {};
    private record Dispatch(String callId,String attemptId,long fence) {}
    private final Semaphore slots=new Semaphore(2);

    @Autowired PublicVideoNarration(JdbcTemplate db,TransactionTemplate tx,ObjectStore objects,Probe probe,ProbeTempFiles temps,
            JobLease leases,DeepgramAsr asr,ObjectMapper mapper,PolicySnapshots policies,@Value("${pf.asr.ffmpeg:ffmpeg}") String ffmpeg,
            @Nullable QueueAdmissionService queueAdmission,@Nullable QuotaGuardService quotaGuard,
            @Nullable LocalHybridVectorRetriever vectorRetriever, @Nullable DurableCallLedgerService ledger,
            @Nullable SegmentedNarrationPlanner segmentedPlanner, @Nullable PipelineCheckpointStore checkpointStore,
            @Value("${pf.asr.segmented-course-enabled:true}") boolean segmentedCourseEnabled) {
        this(db,tx,objects,probe,temps,leases,asr,mapper,policies,ffmpeg,()->{},queueAdmission,quotaGuard,
                vectorRetriever,ledger,segmentedPlanner,checkpointStore,segmentedCourseEnabled);
    }
    PublicVideoNarration(JdbcTemplate db,TransactionTemplate tx,ObjectStore objects,Probe probe,ProbeTempFiles temps,
            JobLease leases,DeepgramAsr asr,ObjectMapper mapper,PolicySnapshots policies,String ffmpeg) {
        this(db,tx,objects,probe,temps,leases,asr,mapper,policies,ffmpeg,()->{},null,null,null,null,null,null,false);
    }
    /** Test seam: {@code beforeCommit} runs after the transcript is mapped and before the commit transaction. */
    PublicVideoNarration(JdbcTemplate db,TransactionTemplate tx,ObjectStore objects,Probe probe,ProbeTempFiles temps,
            JobLease leases,DeepgramAsr asr,ObjectMapper mapper,PolicySnapshots policies,String ffmpeg,Runnable beforeCommit) {
        this(db,tx,objects,probe,temps,leases,asr,mapper,policies,ffmpeg,beforeCommit,null,null,null,null,null,null,false);
    }
    PublicVideoNarration(JdbcTemplate db,TransactionTemplate tx,ObjectStore objects,Probe probe,ProbeTempFiles temps,
            JobLease leases,DeepgramAsr asr,ObjectMapper mapper,PolicySnapshots policies,String ffmpeg,Runnable beforeCommit,
            @Nullable QueueAdmissionService queueAdmission,@Nullable QuotaGuardService quotaGuard) {
        this(db,tx,objects,probe,temps,leases,asr,mapper,policies,ffmpeg,beforeCommit,queueAdmission,quotaGuard,null,null,null,null,false);
    }
    PublicVideoNarration(JdbcTemplate db,TransactionTemplate tx,ObjectStore objects,Probe probe,ProbeTempFiles temps,
            JobLease leases,DeepgramAsr asr,ObjectMapper mapper,PolicySnapshots policies,String ffmpeg,Runnable beforeCommit,
            @Nullable QueueAdmissionService queueAdmission,@Nullable QuotaGuardService quotaGuard,
            @Nullable LocalHybridVectorRetriever vectorRetriever) {
        this(db,tx,objects,probe,temps,leases,asr,mapper,policies,ffmpeg,beforeCommit,queueAdmission,quotaGuard,vectorRetriever,null,null,null,false);
    }
    PublicVideoNarration(JdbcTemplate db,TransactionTemplate tx,ObjectStore objects,Probe probe,ProbeTempFiles temps,
            JobLease leases,DeepgramAsr asr,ObjectMapper mapper,PolicySnapshots policies,String ffmpeg,Runnable beforeCommit,
            @Nullable QueueAdmissionService queueAdmission,@Nullable QuotaGuardService quotaGuard,
            @Nullable LocalHybridVectorRetriever vectorRetriever,@Nullable DurableCallLedgerService ledger,
            @Nullable SegmentedNarrationPlanner segmentedPlanner,@Nullable PipelineCheckpointStore checkpointStore,
            boolean segmentedCourseEnabled) {
        this.db=db;this.tx=tx;this.objects=objects;this.probe=probe;this.temps=temps;this.leases=leases;this.asr=asr;
        this.mapper=mapper;this.policies=policies;this.ffmpeg=ffmpeg;this.beforeCommit=beforeCommit;
        this.queueAdmission=queueAdmission;this.quotaGuard=quotaGuard;this.vectorRetriever=vectorRetriever;this.ledger=ledger;
        this.segmentedPlanner=segmentedPlanner;this.checkpointStore=checkpointStore;
        this.segmentedCourseEnabled=segmentedCourseEnabled && segmentedPlanner != null;
    }

    long maxAllowedCourseDurationMs() {
        return segmentedCourseEnabled ? SegmentedNarrationPlanner.COURSE_MAX_DURATION_MS : DeepgramAsr.MAX_ASR_MILLIS;
    }

    /**
     * Owner-only admission. Anyone else, or an unknown video, gets 404. Not DRAFT or a stale version is 409;
     * over {@link DeepgramAsr#MAX_ASR_MILLIS} is 409 ASR_DURATION_LIMIT and no job is created; an unconfigured
     * adapter is 409 ASR_UNCONFIGURED. The same idempotency key returns its job; an active job of the same
     * (video, version) is returned for any key, like transcript admission.
     */
    Map<String,Object> accept(long owner,String videoId,long sourceVersion,String idem) {
        if(idem==null||!idem.matches("[A-Za-z0-9_-]{8,100}"))throw ApiError.bad("invalid idempotency key");
        QuotaGuardService.Reservation reservation=quotaGuard==null?null:quotaGuard.reserve(owner,"video_asr");
        boolean createdNew=false;
        boolean[] inserted=new boolean[1];
        try {
            Map<String,Object> response=tx.execute(status->{
                if(queueAdmission!=null)queueAdmission.lockLane(OPERATION);
                // Lock the video row so a replace/publish/withdraw cannot cross admission.
                var rows=db.queryForList("SELECT owner_id,source_version,status,duration_ms,content_sha256 FROM pf_public_video WHERE id=? FOR UPDATE",videoId);
                if(rows.size()!=1||((Number)rows.getFirst().get("owner_id")).longValue()!=owner)throw ApiError.missing();
                var row=rows.getFirst();
                if(((Number)row.get("source_version")).longValue()!=sourceVersion)throw ApiError.conflict("video source version changed");
                if(!"DRAFT".equals(row.get("status")))throw ApiError.conflict("video is not draft");
                if(((Number)row.get("duration_ms")).longValue()>maxAllowedCourseDurationMs())throw ApiError.conflict("ASR_DURATION_LIMIT");
                if(!asr.configured())throw ApiError.conflict("ASR_UNCONFIGURED");
                try{asr.validateConfig();}catch(DeepgramAsr.Failure failure){throw ApiError.conflict(failure.code);}
                String digest=digest((String)row.get("content_sha256"),sourceVersion);
                var prior=db.queryForList("SELECT id,request_digest,status FROM pf_job WHERE owner_id=? AND operation='VIDEO_ASR' AND media_id=? AND media_version=? AND idempotency_key=? AND subject_kind='PUBLIC_VIDEO'",
                        owner,videoId,sourceVersion,idem);
                if(!prior.isEmpty()){
                    if(!digest.equals(prior.getFirst().get("request_digest")))throw ApiError.conflict("idempotency key changed input");
                    return accepted((String)prior.getFirst().get("id"),(String)prior.getFirst().get("status"),videoId,sourceVersion);
                }
                var active=db.queryForList("SELECT id,status FROM pf_job WHERE owner_id=? AND operation='VIDEO_ASR' AND media_id=? AND media_version=? AND subject_kind='PUBLIC_VIDEO' AND status IN ('QUEUED','RUNNING') ORDER BY created_at LIMIT 1",
                        owner,videoId,sourceVersion);
                if(!active.isEmpty())return accepted((String)active.getFirst().get("id"),(String)active.getFirst().get("status"),videoId,sourceVersion);
                if(queueAdmission!=null)queueAdmission.admitInCurrentTx(owner,OPERATION);
                String id=UUID.randomUUID().toString();
                long durationMs=((Number)row.get("duration_ms")).longValue();
                int deadlineSeconds=Math.max(300,(int)Math.ceil(Math.max(1L,durationMs)/1_200_000.0)*300);
                db.update("INSERT INTO pf_job(id,owner_id,media_id,media_version,operation,idempotency_key,request_digest,status,deadline_at,subject_kind) VALUES(?,?,?,?,'VIDEO_ASR',?,?,'QUEUED',DATE_ADD(NOW(3),INTERVAL ? SECOND),'PUBLIC_VIDEO')",
                        id,owner,videoId,sourceVersion,idem,digest,deadlineSeconds);
                policies.record(id);
                db.update("INSERT INTO pf_outbox(job_id) VALUES(?)",id);
                inserted[0]=true;
                return accepted(id,"QUEUED",videoId,sourceVersion);
            });
            createdNew=inserted[0];
            return response;
        } catch(DuplicateKeyException concurrent) {throw ApiError.conflict("concurrent idempotency request");}
        finally {if(!createdNew&&quotaGuard!=null)quotaGuard.refund(reservation);}
    }
    private static Map<String,Object> accepted(String id,String status,String videoId,long version) {
        var out=new LinkedHashMap<String,Object>();
        out.put("task_id",id);out.put("status",status);out.put("video_id",videoId);out.put("source_version",version);
        return out;
    }
    /** request_digest = sha256(content_sha256|source_version|asr_config_version). */
    private String digest(String contentSha256,long version) {return TranscriptService.hash(contentSha256+"|"+version+"|"+asr.configVersion());}

    void run(String id) {
        if(!slots.tryAcquire())return;
        try {
            var claim=leases.claim(id,SUBJECT);
            if(claim!=null)execute(claim);
        } finally {slots.release();}
    }

    /** One attempt under {@code claim}; package-private so a test can drive two workers' claims in order. */
    void execute(JobLease.Claim claim) {
        Path source=null,wav=null;String videoId=null;
        try {
            var jobs=db.queryForList("SELECT media_id,request_digest FROM pf_job WHERE id=? AND operation='VIDEO_ASR' AND subject_kind='PUBLIC_VIDEO'",claim.taskId());
            if(jobs.size()!=1)throw new IllegalStateException("not a narration job");
            videoId=(String)jobs.getFirst().get("media_id");
            if(!digest(claim.contentHash(),claim.mediaVersion()).equals(jobs.getFirst().get("request_digest")))throw new DeepgramAsr.Failure("ASR_CONFIG_CHANGED");
            var videos=db.queryForList("SELECT duration_ms FROM pf_public_video WHERE id=?",videoId);
            if(videos.size()!=1)throw new IllegalStateException("video missing");
            long duration=((Number)videos.getFirst().get("duration_ms")).longValue();
            if(duration<=0||duration>maxAllowedCourseDurationMs())throw new DeepgramAsr.Failure("ASR_DURATION_LIMIT");
            source=temps.create();
            objects.copyTo(claim.objectKey(),source,160L*1024*1024);
            if(!TranscriptService.hash(source).equals(claim.contentHash()))throw new DeepgramAsr.Failure("MEDIA_HASH_CHANGED");
            var details=probe.inspect(source,Duration.ofSeconds(12),()->!leases.renew(claim,SUBJECT));
            if(((Number)details.get("audio_stream_count")).intValue()!=1)throw new DeepgramAsr.Failure("ASR_MULTI_TRACK_UNSUPPORTED");
            long audioOffset=((Number)details.get("audio_start_ms")).longValue();
            if(audioOffset<0||audioOffset>=duration)throw new DeepgramAsr.Failure("ASR_TIMELINE_INVALID");
            long ownerId=db.queryForObject("SELECT owner_id FROM pf_job WHERE id=?",Long.class,claim.taskId());
            List<Unit> units;
            DeepgramAsr.Result result;
            if (segmentedCourseEnabled && segmentedPlanner != null && duration > SegmentedNarrationPlanner.DEFAULT_WINDOW_MS) {
                var segmentedOutcome = transcribeSegmentedWithCheckpoints(claim, ownerId, source, audioOffset, duration);
                units = segmentedOutcome.units();
                result = segmentedOutcome.metaResult();
            } else {
                wav=temps.create();
                AudioExtract.toWav(ffmpeg,source,wav,()->!leases.renew(claim,SUBJECT));
                Duration budget=claim.remaining().minusSeconds(20);
                if(budget.isNegative()||budget.isZero())throw new DeepgramAsr.Failure("ASR_TIMEOUT");
                Dispatch dispatch=beginDispatch(ownerId,asr.configVersion());
                try {
                    result=asr.transcribe(wav,budget,()->!leases.renew(claim,SUBJECT),duration-audioOffset,true);
                    settle(dispatch);
                } catch (Exception error) {
                    markUnknown(dispatch,error instanceof DeepgramAsr.Failure failure ? failure.code : "ASR_NETWORK");
                    throw error;
                }
                units=toUnits(result.segments(),audioOffset,duration);
            }
            beforeCommit.run();
            Outcome outcome=commit(claim,videoId,units,duration,result);
            if(outcome==Outcome.LEASE_LOST) {
                leases.fail(claim,"NARRATION_NOT_PUBLISHED",SUBJECT);
            } else if(outcome==Outcome.COMMITTED) {
                if (checkpointStore != null) {
                    checkpointStore.clear(claim.taskId(), OPERATION);
                }
                if (!units.isEmpty()) {
                    autoIndexNarrationUnits(videoId,claim.mediaVersion());
                }
            }
        } catch(Exception error) {
            String code=error instanceof DeepgramAsr.Failure failure?failure.code:"VIDEO_ASR_FAILED";
            log.warn("video_asr_failed task_id={} classification={}",claim.taskId(),error instanceof DeepgramAsr.Failure?code:error.getClass().getSimpleName());
            try {
                if(videoId==null)leases.fail(claim,code,SUBJECT);else failed(claim,videoId,code);
            } catch(RuntimeException settleError) {
                // The failure itself could not be recorded (claim moved under us, database hiccup): the
                // lease path still applies; expireTerminated()/recoverable() cover anything left RUNNING.
                log.warn("video_asr_settle_failed task_id={} type={}",claim.taskId(),settleError.getClass().getSimpleName());
                leases.fail(claim,code,SUBJECT);
            }
        } finally {
            temps.cleanup(wav,null);temps.cleanup(source,null);
        }
    }
    private record SegmentedOutcome(List<Unit> units, DeepgramAsr.Result metaResult) {}

    private SegmentedOutcome transcribeSegmentedWithCheckpoints(
            JobLease.Claim claim, long ownerId, Path source, long audioOffset, long durationMs) throws Exception {
        SegmentedNarrationPlanner.NarrationPlan plan =
                segmentedPlanner.plan(SegmentedNarrationPlanner.Track.PUBLIC_COURSE, durationMs);
        Map<Integer, PipelineCheckpointStore.ChunkCheckpoint> completed =
                checkpointStore == null ? Map.of() : checkpointStore.loadCompleted(claim.taskId(), OPERATION);
        List<SegmentedNarrationPlanner.TimedUtterance> allUtterances = new ArrayList<>();
        DeepgramAsr.Result lastResult = null;
        for (SegmentedNarrationPlanner.TranscriptionWindow window : plan.windows()) {
            PipelineCheckpointStore.ChunkCheckpoint cached = completed.get(window.index());
            if (cached != null && cached.unitsJson() != null) {
                List<SegmentedNarrationPlanner.TimedUtterance> restored =
                        mapper.readValue(cached.unitsJson(), UTTERANCE_LIST_TYPE);
                allUtterances.addAll(restored);
                continue;
            }
            Path windowWav = temps.create();
            try {
                long spanMs = Math.max(1000L, window.endMs() - window.startMs());
                AudioExtract.toWavWindow(ffmpeg, source, windowWav, window.startMs(), spanMs,
                        () -> !leases.renew(claim, SUBJECT));
                Duration budget = claim.remaining().minusSeconds(15);
                if (budget.isNegative() || budget.isZero()) {
                    throw new DeepgramAsr.Failure("ASR_TIMEOUT");
                }
                Dispatch dispatch = beginDispatch(ownerId, asr.configVersion());
                DeepgramAsr.Result chunkResult;
                try {
                    chunkResult = asr.transcribe(windowWav, budget, () -> !leases.renew(claim, SUBJECT), spanMs, true);
                    settle(dispatch);
                } catch (Exception error) {
                    markUnknown(dispatch, error instanceof DeepgramAsr.Failure failure ? failure.code : "ASR_NETWORK");
                    throw error;
                }
                lastResult = chunkResult;
                List<SegmentedNarrationPlanner.TimedUtterance> windowUtterances = new ArrayList<>();
                for (DeepgramAsr.Segment seg : chunkResult.segments()) {
                    String text = seg.text() == null ? "" : seg.text().strip();
                    if (text.isEmpty()) {
                        continue;
                    }
                    long absStart = Math.min(durationMs, Math.max(0L, audioOffset + window.startMs() + seg.startMs()));
                    long absEnd = Math.min(durationMs, Math.max(absStart + 1L, audioOffset + window.startMs() + seg.endMs()));
                    windowUtterances.add(new SegmentedNarrationPlanner.TimedUtterance(
                            window.index(), absStart, absEnd, text));
                }
                allUtterances.addAll(windowUtterances);
                if (checkpointStore != null) {
                    checkpointStore.saveCompleted(
                            claim.taskId(), OPERATION, window.index(), window.startMs(), window.endMs(),
                            mapper.writeValueAsString(windowUtterances));
                }
            } finally {
                temps.cleanup(windowWav, null);
            }
        }
        List<SegmentedNarrationPlanner.MergedSegment> merged =
                segmentedPlanner.mergeWindowSegments(plan.windows(), allUtterances);
        List<Unit> finalUnits = new ArrayList<>(merged.size());
        for (SegmentedNarrationPlanner.MergedSegment seg : merged) {
            finalUnits.add(new Unit(seg.unitKey(), seg.startMs(), seg.endMs(), seg.text()));
        }
        DeepgramAsr.Result meta = lastResult != null
                ? lastResult
                : new DeepgramAsr.Result(List.of(), "{}", "deepgram", asr.configVersion(), "segmented");
        return new SegmentedOutcome(finalUnits, meta);
    }

    @Nullable private Dispatch beginDispatch(long ownerId,String model){
        if(ledger==null)return null;ledger.ensureBudget(ownerId,"ASR",1_000_000L);String attempt=UUID.randomUUID().toString();
        String call=ledger.prepareCall(ownerId,"ASR",null,attempt,1,1,TranscriptService.hash(model+"|"+ownerId),"deepgram",model);
        if(!ledger.markDispatching(call,attempt,1,Duration.ofMinutes(5))){ledger.releasePreparedOrFailedBeforeDispatch(call,attempt,1,"DISPATCH_NOT_GRANTED");throw new IllegalStateException("dispatch not granted");}
        return new Dispatch(call,attempt,1);
    }
    private void markUnknown(@Nullable Dispatch dispatch,String code){if(dispatch!=null)ledger.markUnknown(dispatch.callId(),dispatch.attemptId(),dispatch.fence(),code);}
    private void settle(@Nullable Dispatch dispatch){if(dispatch==null)return;ledger.stageResult(dispatch.callId(),dispatch.attemptId(),dispatch.fence(),"UNKNOWN",null,null,null,"deepgram",null,null);ledger.commitCall(dispatch.callId(),dispatch.attemptId(),dispatch.fence(),1);}

    private Outcome commit(JobLease.Claim claim,String videoId,List<Unit> units,long duration,DeepgramAsr.Result result) {
        String json;
        try {
            var body=new LinkedHashMap<String,Object>();
            body.put("video_id",videoId);body.put("source_version",claim.mediaVersion());
            body.put("coverage",units.isEmpty()?"NO_SPEECH":"SUCCEEDED");body.put("unit_count",units.size());
            body.put("provider",result.provider());body.put("model",result.model());
            json=mapper.writeValueAsString(body);
        } catch(Exception error) {throw new IllegalStateException(error);}
        return tx.execute(status->{
            // Lock order: video row, then job row (same as admission). pf_video_stats is not touched here.
            var video=lockVideo(videoId);
            if(!ownsLiveClaim(lockJob(claim),claim))return Outcome.LEASE_LOST;
            String refusal=subjectChange(video,claim);
            if(refusal!=null){settle(claim,refusal);return Outcome.REFUSED;}
            db.update("DELETE FROM pf_video_segment WHERE video_id=? AND source_version=? AND origin='ASR'",videoId,claim.mediaVersion());
            if (!units.isEmpty()) {
                db.batchUpdate(
                        "INSERT INTO pf_video_segment(video_id,source_version,start_ms,end_ms,source_type,text_content,origin,time_precision,unit_key,job_id,text_sha256) VALUES(?,?,?,?,'NARRATION',?,'ASR','UTTERANCE',?,?,?)",
                        units, 200, (ps, unit) -> {
                            ps.setString(1, videoId);
                            ps.setLong(2, claim.mediaVersion());
                            ps.setLong(3, unit.startMs());
                            ps.setLong(4, unit.endMs());
                            ps.setString(5, unit.text());
                            ps.setString(6, unit.key());
                            ps.setString(7, claim.taskId());
                            ps.setString(8, TranscriptService.hash(unit.text()));
                        });
            }
            cover(videoId,claim.mediaVersion(),duration,units.isEmpty()?"NO_SPEECH":"SUCCEEDED",null,claim.taskId());
            db.update("UPDATE pf_public_video SET evidence_revision=evidence_revision+1,updated_at=updated_at WHERE id=?",
                    videoId);
            // The subject-joined publish re-checks DRAFT, version, epoch, token and lease in one statement;
            // zero rows rolls the units and the coverage back with it.
            if(!leases.publish(claim,json,SUBJECT))throw new IllegalStateException("claim changed during narration publication");
            return Outcome.COMMITTED;
        });
    }

    /**
     * S2 best-effort post-commit indexing: builds coverage-gated embeddings for the committed ASR
     * narration units of this version without ever rolling back or blocking the completed transcript.
     */
    void autoIndexNarrationUnits(String videoId,long sourceVersion) {
        if(vectorRetriever==null)return;
        try {
            var rows=db.queryForList("SELECT id,start_ms,end_ms,source_type,text_content FROM pf_video_segment "
                    +"WHERE video_id=? AND source_version=? AND source_type='NARRATION' ORDER BY start_ms,id",videoId,sourceVersion);
            if(rows.isEmpty())return;
            List<RetrievalPort.IndexDocument> docs=new ArrayList<>(rows.size());
            for(var row:rows) {
                docs.add(new RetrievalPort.IndexDocument(
                        String.valueOf(row.get("id")),
                        videoId,
                        sourceVersion,
                        ((Number)row.get("start_ms")).longValue(),
                        ((Number)row.get("end_ms")).longValue(),
                        String.valueOf(row.get("source_type")),
                        String.valueOf(row.get("text_content"))));
            }
            Integer incompleteVisual=db.queryForObject(
                    "SELECT COUNT(*) FROM pf_video_unit WHERE video_id=? AND source_version=? AND modality='VISUAL' AND status<>'SUCCEEDED'",
                    Integer.class,videoId,sourceVersion);
            boolean visualReady=incompleteVisual==null||incompleteVisual==0;
            var coverage=new AnalysisModeRouter.BranchCoverage(true,visualReady,false,sourceVersion);
            var prepared = vectorRetriever.prepareWithCoverageGate(videoId, sourceVersion, coverage, docs);
            // A concurrent withdraw/replace owns the same row exclusively. Never hold it across embedding I/O.
            var indexed = tx.execute(status -> {
                var videos = db.queryForList("SELECT status, source_version FROM pf_public_video WHERE id=? FOR SHARE", videoId);
                if (videos.isEmpty() || "WITHDRAWN".equals(videos.getFirst().get("status"))
                        || ((Number) videos.getFirst().get("source_version")).longValue() != sourceVersion) {
                    log.info("video_narration_vector_index_aborted_stale video_id={} source_version={}", videoId, sourceVersion);
                    return new RetrievalPort.IndexWriteResult(false, "SOURCE_STALE", List.of(), 0);
                }
                return prepared.persist();
            });
            if ("SOURCE_STALE".equals(indexed.blockedReason())) return;
            log.info("video_narration_vector_indexed video_id={} source_version={} allowed={} indexed_count={} mode={}",
                    videoId,sourceVersion,indexed.indexed(),indexed.documentCount(),vectorRetriever.retrievalMode());
        } catch(RuntimeException indexFailure) {
            log.warn("video_narration_vector_index_skipped video_id={} source_version={} type={}",
                    videoId,sourceVersion,indexFailure.getClass().getSimpleName());
        }
    }

    /** A failed attempt: coverage FAILED for the still-current draft, or the subject change code; never NO_SPEECH. */
    private void failed(JobLease.Claim claim,String videoId,String code) {
        boolean settled=Boolean.TRUE.equals(tx.execute(status->{
            var video=lockVideo(videoId);
            if(!ownsLiveClaim(lockJob(claim),claim))return false;
            String refusal=subjectChange(video,claim);
            if(refusal!=null){settle(claim,refusal);return true;}
            cover(videoId,claim.mediaVersion(),((Number)video.get("duration_ms")).longValue(),"FAILED",code,claim.taskId());
            settle(claim,code);
            return true;
        }));
        // Not ours to settle here: a cancel request takes the cancel branch, a lost claim changes nothing.
        if(!settled)leases.fail(claim,code,SUBJECT);
    }

    private Map<String,Object> lockVideo(String videoId) {
        var rows=db.queryForList("SELECT source_version,status,duration_ms FROM pf_public_video WHERE id=? FOR UPDATE",videoId);
        return rows.size()==1?rows.getFirst():null;
    }
    private Map<String,Object> lockJob(JobLease.Claim claim) {
        var rows=db.queryForList("SELECT status,epoch,claim_token,cancel_requested,lease_until>NOW(3) AS live,deadline_at>NOW(3) AS deadline_live FROM pf_job WHERE id=? FOR UPDATE",claim.taskId());
        return rows.size()==1?rows.getFirst():null;
    }
    private static boolean ownsLiveClaim(Map<String,Object> job,JobLease.Claim claim) {
        return job!=null&&"RUNNING".equals(job.get("status"))&&((Number)job.get("epoch")).longValue()==claim.epoch()
                &&claim.token().equals(job.get("claim_token"))&&!truthy(job.get("cancel_requested"))
                &&truthy(job.get("live"))&&truthy(job.get("deadline_live"));
    }
    private static String subjectChange(Map<String,Object> video,JobLease.Claim claim) {
        if(video==null)return STATE_CHANGED;
        if(((Number)video.get("source_version")).longValue()!=claim.mediaVersion())return VERSION_CHANGED;
        if(!"DRAFT".equals(video.get("status")))return STATE_CHANGED;
        return null;
    }
    /** Terminal FAILED under the caller's locks; the same claim conditions as JobLease's fail branch. */
    private void settle(JobLease.Claim claim,String code) {
        if(db.update("UPDATE pf_job SET status='FAILED',failure_code=?,lease_until=NULL,claim_token=NULL,updated_at=NOW(3) WHERE id=? AND epoch=? AND claim_token=? AND status='RUNNING' AND lease_until>NOW(3) AND deadline_at>NOW(3) AND cancel_requested=FALSE AND subject_kind='PUBLIC_VIDEO'",
                code,claim.taskId(),claim.epoch(),claim.token())!=1) {
            throw new IllegalStateException("claim changed while settling a narration job");
        }
    }
    private void cover(String videoId,long version,long duration,String status,String failureCode,String jobId) {
        db.update("INSERT INTO pf_video_unit(video_id,source_version,modality,unit_key,start_ms,end_ms,status,failure_code,job_id) VALUES(?,?,?,?,0,?,?,?,?) AS fresh "
                + "ON DUPLICATE KEY UPDATE start_ms=fresh.start_ms,end_ms=fresh.end_ms,status=fresh.status,failure_code=fresh.failure_code,job_id=fresh.job_id,updated_at=NOW(3)",
                videoId,version,MODALITY,COVERAGE_KEY,duration,status,failureCode,jobId);
    }
    private static boolean truthy(Object value) {return Boolean.TRUE.equals(value)||value instanceof Number number&&number.intValue()==1;}

    /** Owner-only coverage of one current, not withdrawn version, plus its latest narration job. */
    Map<String,Object> units(String videoId,long owner,long sourceVersion) {
        var rows=db.queryForList("SELECT owner_id,source_version,status FROM pf_public_video WHERE id=?",videoId);
        if(rows.size()!=1||((Number)rows.getFirst().get("owner_id")).longValue()!=owner)throw ApiError.missing();
        if(((Number)rows.getFirst().get("source_version")).longValue()!=sourceVersion||"WITHDRAWN".equals(rows.getFirst().get("status")))throw ApiError.missing();
        List<Map<String,Object>> units=db.query("SELECT modality,unit_key,start_ms,end_ms,status,failure_code,job_id,updated_at FROM pf_video_unit WHERE video_id=? AND source_version=? ORDER BY modality,unit_key",
                (rs,n)->{
                    Map<String,Object> unit=new LinkedHashMap<>();
                    unit.put("modality",rs.getString("modality"));unit.put("unit_key",rs.getString("unit_key"));
                    unit.put("start_ms",rs.getLong("start_ms"));unit.put("end_ms",rs.getLong("end_ms"));
                    unit.put("status",rs.getString("status"));unit.put("failure_code",rs.getString("failure_code"));
                    unit.put("job_id",rs.getString("job_id"));unit.put("updated_at",rs.getTimestamp("updated_at").toInstant().toString());
                    return unit;
                },videoId,sourceVersion);
        var latest=db.queryForList("SELECT id,status,failure_code FROM pf_job WHERE owner_id=? AND operation='VIDEO_ASR' AND subject_kind='PUBLIC_VIDEO' AND media_id=? AND media_version=? ORDER BY created_at DESC,id DESC LIMIT 1",
                owner,videoId,sourceVersion);
        var out=new LinkedHashMap<String,Object>();
        out.put("video_id",videoId);out.put("source_version",sourceVersion);out.put("units",units);
        if(latest.isEmpty())out.put("latest_job",null);
        else {
            var job=new LinkedHashMap<String,Object>();
            job.put("task_id",latest.getFirst().get("id"));job.put("status",latest.getFirst().get("status"));
            job.put("failure_code",latest.getFirst().get("failure_code"));
            out.put("latest_job",job);
        }
        return out;
    }

    /**
     * Deepgram utterances to units. Times are the provider's milliseconds plus the audio track offset; they
     * must start inside the video and end no later than its duration (the provider's 250 ms rounding
     * tolerance is clamped, never extended). Text over {@link #MAX_UNIT_CHARS} is split at sentence ends,
     * a sentence longer than the cap at the cap; nothing is dropped. Sub-units share the original range
     * equally, an approximation that keeps the UTTERANCE precision label. Speaker ids are not stored.
     */
    static List<Unit> toUnits(List<DeepgramAsr.Segment> segments,long audioOffsetMs,long durationMs) throws DeepgramAsr.Failure {
        List<Unit> units=new ArrayList<>();
        for(var segment:segments) {
            long start=segment.startMs()+audioOffsetMs,end=segment.endMs()+audioOffsetMs;
            if(start<0||start>=durationMs||end<=start||end>durationMs+250)throw new DeepgramAsr.Failure("ASR_TIME_INVALID");
            end=Math.min(end,durationMs);
            String text=segment.text()==null?"":segment.text().strip();
            if(text.isEmpty())throw new DeepgramAsr.Failure("ASR_TEXT_INVALID");
            List<String> pieces=split(text);
            if(pieces.size()==1){units.add(new Unit("asr:"+segment.id(),start,end,text));continue;}
            long span=end-start;int count=pieces.size();
            if(span<count)throw new DeepgramAsr.Failure("ASR_TIME_INVALID");
            for(int index=0;index<count;index++) {
                units.add(new Unit("asr:"+segment.id()+"#"+(index+1),start+span*index/count,start+span*(index+1)/count,pieces.get(index)));
            }
        }
        return units;
    }
    static List<String> split(String text) {
        if(text.length()<=MAX_UNIT_CHARS)return List.of(text);
        List<String> pieces=new ArrayList<>();StringBuilder sentence=new StringBuilder();
        for(int index=0;index<text.length();index++) {
            char current=text.charAt(index);sentence.append(current);
            boolean end="。！？!?；;…".indexOf(current)>=0||current=='.'&&(index+1==text.length()||Character.isWhitespace(text.charAt(index+1)));
            if(end){addCapped(pieces,sentence.toString());sentence.setLength(0);}
        }
        if(!sentence.isEmpty())addCapped(pieces,sentence.toString());
        List<String> chunks=new ArrayList<>();StringBuilder chunk=new StringBuilder();
        for(String piece:pieces) {
            if(!chunk.isEmpty()&&chunk.length()+piece.length()>MAX_UNIT_CHARS){chunks.add(chunk.toString());chunk.setLength(0);}
            chunk.append(piece);
        }
        if(!chunk.isEmpty())chunks.add(chunk.toString());
        return chunks;
    }
    private static void addCapped(List<String> pieces,String sentence) {
        String rest=sentence;
        while(rest.length()>MAX_UNIT_CHARS) {
            int cut=Character.isHighSurrogate(rest.charAt(MAX_UNIT_CHARS-1))?MAX_UNIT_CHARS-1:MAX_UNIT_CHARS;
            pieces.add(rest.substring(0,cut));rest=rest.substring(cut);
        }
        if(!rest.isEmpty())pieces.add(rest);
    }
}
