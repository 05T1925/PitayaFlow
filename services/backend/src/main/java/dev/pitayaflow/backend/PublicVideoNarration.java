package dev.pitayaflow.backend;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.pitayaflow.backend.evidence.AnalysisModeRouter;
import dev.pitayaflow.backend.narration.PipelineCheckpointStore;
import dev.pitayaflow.backend.narration.PipelineCheckpointStore.WindowStage;
import dev.pitayaflow.backend.narration.SegmentedNarrationPlanner;
import dev.pitayaflow.backend.narration.SegmentedNarrationPlanner.TimedUtterance;
import dev.pitayaflow.backend.narration.SegmentedNarrationPlanner.TranscriptionWindow;
import dev.pitayaflow.backend.resilience.QueueAdmissionService;
import dev.pitayaflow.backend.resilience.QuotaGuardService;
import dev.pitayaflow.backend.resilience.DurableCallLedgerService;
import dev.pitayaflow.backend.retrieval.LocalHybridVectorRetriever;
import dev.pitayaflow.backend.retrieval.RetrievalPort;
import dev.pitayaflow.backend.trace.TraceStudioService;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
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
 * {@link ObjectStore#copyToAndHash}, checking the lease and hashing in the same bounded pass.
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
    private static final Duration LEDGER_LEASE = Duration.ofSeconds(60);
    private static final int MAX_EXTRACT_BUSY_RETRIES = 3;
    record Unit(String key,long startMs,long endMs,String text) {}
    private record TerminalResult(String json, List<WindowStage> stages, @Nullable String failureCode) {
        boolean published() { return failureCode == null; }
    }
    private final JdbcTemplate db;private final TransactionTemplate tx;private final ObjectStore objects;private final Probe probe;
    private final ProbeTempFiles temps;private final JobLease leases;private final DeepgramAsr asr;private final ObjectMapper mapper;
    private final PolicySnapshots policies;private final String ffmpeg;private final Runnable beforeCommit;
    @Nullable private final QueueAdmissionService queueAdmission;@Nullable private final QuotaGuardService quotaGuard;
    @Nullable private final LocalHybridVectorRetriever vectorRetriever;
    @Nullable private final DurableCallLedgerService ledger;
    @Nullable private final SegmentedNarrationPlanner segmentedPlanner;
    @Nullable private final PipelineCheckpointStore checkpointStore;
    @Nullable private final MediaProcessGuard mediaProcessGuard;
    @Nullable private final AttemptTraceService attemptTraces;
    @Nullable private final TraceStudioService traceStudio;
    private final boolean segmentedCourseEnabled;
    private volatile long leaseRenewIntervalNanos = TimeUnit.SECONDS.toNanos(15);
    private volatile long extractBusyRetryBaseMs = 1_000L;
    private record Dispatch(String callId, String attemptId, long fence, int windowIndex) {}
    private record WindowResult(
            int schema,
            String provider,
            String model,
            List<TimedUtterance> utterances,
            @JsonProperty("call_id") String callId,
            @JsonProperty("attempt_id") String attemptId,
            @JsonProperty("ledger_state") String ledgerState,
            long epoch,
            @JsonProperty("at_ms") long atMs,
            @JsonProperty("duration_ms") long durationMs,
            @JsonProperty("single_units") List<Unit> singleUnits,
            @JsonProperty("http_attempts") @Nullable Integer httpAttempts,
            @JsonProperty("audio_seconds_sent") @Nullable Double audioSecondsSent,
            @JsonProperty("provider_duration_ms") @Nullable Long providerDurationMs,
            @JsonProperty("provider_request_id") @Nullable String providerRequestId,
            @JsonProperty("reused_from_job_id") @Nullable String reusedFromJobId) {}
    private record Transcription(List<Unit> units, String provider, String model) {}
    private record Run(JobLease.Claim claim, String videoId, long ownerId, String requestDigest,
            long startedNanos, List<WindowStage> stages) {
        boolean segmented() { return stages.size() > 1; }
        long elapsedMs() { return (System.nanoTime() - startedNanos) / 1_000_000L; }
    }
    private final Semaphore slots=new Semaphore(2);

    @Autowired PublicVideoNarration(JdbcTemplate db,TransactionTemplate tx,ObjectStore objects,Probe probe,ProbeTempFiles temps,
            JobLease leases,DeepgramAsr asr,ObjectMapper mapper,PolicySnapshots policies,@Value("${pf.asr.ffmpeg:ffmpeg}") String ffmpeg,
            @Nullable QueueAdmissionService queueAdmission,@Nullable QuotaGuardService quotaGuard,
            @Nullable LocalHybridVectorRetriever vectorRetriever, @Nullable DurableCallLedgerService ledger,
            @Nullable SegmentedNarrationPlanner segmentedPlanner, @Nullable PipelineCheckpointStore checkpointStore,
            @Value("${pf.asr.segmented-course-enabled:true}") boolean segmentedCourseEnabled,
            @Nullable MediaProcessGuard mediaProcessGuard, @Nullable AttemptTraceService attemptTraces,
            @Nullable TraceStudioService traceStudio) {
        this(db,tx,objects,probe,temps,leases,asr,mapper,policies,ffmpeg,()->{},queueAdmission,quotaGuard,
                vectorRetriever,ledger,segmentedPlanner,checkpointStore,segmentedCourseEnabled,mediaProcessGuard,
                attemptTraces,traceStudio);
    }
    PublicVideoNarration(JdbcTemplate db,TransactionTemplate tx,ObjectStore objects,Probe probe,ProbeTempFiles temps,
            JobLease leases,DeepgramAsr asr,ObjectMapper mapper,PolicySnapshots policies,String ffmpeg,
            @Nullable QueueAdmissionService queueAdmission,@Nullable QuotaGuardService quotaGuard,
            @Nullable LocalHybridVectorRetriever vectorRetriever,@Nullable DurableCallLedgerService ledger,
            @Nullable SegmentedNarrationPlanner segmentedPlanner,@Nullable PipelineCheckpointStore checkpointStore,
            boolean segmentedCourseEnabled) {
        this(db,tx,objects,probe,temps,leases,asr,mapper,policies,ffmpeg,queueAdmission,quotaGuard,
                vectorRetriever,ledger,segmentedPlanner,checkpointStore,segmentedCourseEnabled,null,null,null);
    }
    PublicVideoNarration(JdbcTemplate db,TransactionTemplate tx,ObjectStore objects,Probe probe,ProbeTempFiles temps,
            JobLease leases,DeepgramAsr asr,ObjectMapper mapper,PolicySnapshots policies,String ffmpeg) {
        this(db,tx,objects,probe,temps,leases,asr,mapper,policies,ffmpeg,()->{},null,null,null,null,null,null,false,null,null,null);
    }
    /** Test seam: {@code beforeCommit} runs after the transcript is mapped and before the commit transaction. */
    PublicVideoNarration(JdbcTemplate db,TransactionTemplate tx,ObjectStore objects,Probe probe,ProbeTempFiles temps,
            JobLease leases,DeepgramAsr asr,ObjectMapper mapper,PolicySnapshots policies,String ffmpeg,Runnable beforeCommit) {
        this(db,tx,objects,probe,temps,leases,asr,mapper,policies,ffmpeg,beforeCommit,null,null,null,null,null,null,false,null,null,null);
    }
    PublicVideoNarration(JdbcTemplate db,TransactionTemplate tx,ObjectStore objects,Probe probe,ProbeTempFiles temps,
            JobLease leases,DeepgramAsr asr,ObjectMapper mapper,PolicySnapshots policies,String ffmpeg,Runnable beforeCommit,
            @Nullable QueueAdmissionService queueAdmission,@Nullable QuotaGuardService quotaGuard) {
        this(db,tx,objects,probe,temps,leases,asr,mapper,policies,ffmpeg,beforeCommit,queueAdmission,quotaGuard,null,null,null,null,false,null,null,null);
    }
    PublicVideoNarration(JdbcTemplate db,TransactionTemplate tx,ObjectStore objects,Probe probe,ProbeTempFiles temps,
            JobLease leases,DeepgramAsr asr,ObjectMapper mapper,PolicySnapshots policies,String ffmpeg,Runnable beforeCommit,
            @Nullable QueueAdmissionService queueAdmission,@Nullable QuotaGuardService quotaGuard,
            @Nullable LocalHybridVectorRetriever vectorRetriever) {
        this(db,tx,objects,probe,temps,leases,asr,mapper,policies,ffmpeg,beforeCommit,queueAdmission,quotaGuard,vectorRetriever,null,null,null,false,null,null,null);
    }
    PublicVideoNarration(JdbcTemplate db,TransactionTemplate tx,ObjectStore objects,Probe probe,ProbeTempFiles temps,
            JobLease leases,DeepgramAsr asr,ObjectMapper mapper,PolicySnapshots policies,String ffmpeg,Runnable beforeCommit,
            @Nullable QueueAdmissionService queueAdmission,@Nullable QuotaGuardService quotaGuard,
            @Nullable LocalHybridVectorRetriever vectorRetriever,@Nullable DurableCallLedgerService ledger,
            @Nullable SegmentedNarrationPlanner segmentedPlanner,@Nullable PipelineCheckpointStore checkpointStore,
            boolean segmentedCourseEnabled) {
        this(db,tx,objects,probe,temps,leases,asr,mapper,policies,ffmpeg,beforeCommit,queueAdmission,quotaGuard,
                vectorRetriever,ledger,segmentedPlanner,checkpointStore,segmentedCourseEnabled,null,null,null);
    }
    PublicVideoNarration(JdbcTemplate db,TransactionTemplate tx,ObjectStore objects,Probe probe,ProbeTempFiles temps,
            JobLease leases,DeepgramAsr asr,ObjectMapper mapper,PolicySnapshots policies,String ffmpeg,
            @Nullable QueueAdmissionService queueAdmission,@Nullable QuotaGuardService quotaGuard,
            @Nullable LocalHybridVectorRetriever vectorRetriever,@Nullable DurableCallLedgerService ledger,
            @Nullable SegmentedNarrationPlanner segmentedPlanner,@Nullable PipelineCheckpointStore checkpointStore,
            boolean segmentedCourseEnabled,@Nullable MediaProcessGuard mediaProcessGuard) {
        this(db,tx,objects,probe,temps,leases,asr,mapper,policies,ffmpeg,queueAdmission,quotaGuard,
                vectorRetriever,ledger,segmentedPlanner,checkpointStore,segmentedCourseEnabled,mediaProcessGuard,null,null);
    }
    /** Test seam matching the long-course constructor without a commit hook. */
    PublicVideoNarration(JdbcTemplate db,TransactionTemplate tx,ObjectStore objects,Probe probe,ProbeTempFiles temps,
            JobLease leases,DeepgramAsr asr,ObjectMapper mapper,PolicySnapshots policies,String ffmpeg,
            @Nullable QueueAdmissionService queueAdmission,@Nullable QuotaGuardService quotaGuard,
            @Nullable LocalHybridVectorRetriever vectorRetriever,@Nullable DurableCallLedgerService ledger,
            @Nullable SegmentedNarrationPlanner segmentedPlanner,@Nullable PipelineCheckpointStore checkpointStore,
            boolean segmentedCourseEnabled,@Nullable AttemptTraceService attemptTraces,@Nullable TraceStudioService traceStudio) {
        this(db,tx,objects,probe,temps,leases,asr,mapper,policies,ffmpeg,()->{},queueAdmission,quotaGuard,
                vectorRetriever,ledger,segmentedPlanner,checkpointStore,segmentedCourseEnabled,null,attemptTraces,traceStudio);
    }
    private PublicVideoNarration(JdbcTemplate db,TransactionTemplate tx,ObjectStore objects,Probe probe,ProbeTempFiles temps,
            JobLease leases,DeepgramAsr asr,ObjectMapper mapper,PolicySnapshots policies,String ffmpeg,Runnable beforeCommit,
            @Nullable QueueAdmissionService queueAdmission,@Nullable QuotaGuardService quotaGuard,
            @Nullable LocalHybridVectorRetriever vectorRetriever,@Nullable DurableCallLedgerService ledger,
            @Nullable SegmentedNarrationPlanner segmentedPlanner,@Nullable PipelineCheckpointStore checkpointStore,
            boolean segmentedCourseEnabled,@Nullable MediaProcessGuard mediaProcessGuard,
            @Nullable AttemptTraceService attemptTraces,@Nullable TraceStudioService traceStudio) {
        this.db=db;this.tx=tx;this.objects=objects;this.probe=probe;this.temps=temps;this.leases=leases;this.asr=asr;
        this.mapper=mapper;this.policies=policies;this.ffmpeg=ffmpeg;this.beforeCommit=beforeCommit;
        this.queueAdmission=queueAdmission;this.quotaGuard=quotaGuard;this.vectorRetriever=vectorRetriever;this.ledger=ledger;
        this.segmentedPlanner=segmentedPlanner;this.checkpointStore=checkpointStore;
        this.mediaProcessGuard=mediaProcessGuard;
        this.attemptTraces=attemptTraces;
        this.traceStudio=traceStudio;
        this.segmentedCourseEnabled=segmentedCourseEnabled && segmentedPlanner != null;
    }

    long maxAllowedCourseDurationMs() {
        return segmentedCourseEnabled ? SegmentedNarrationPlanner.COURSE_MAX_DURATION_MS : DeepgramAsr.MAX_ASR_MILLIS;
    }

    /** Package-private test seams for deterministic lease-renewal and busy-backoff verification. */
    void setLeaseRenewIntervalForTest(Duration interval) {
        this.leaseRenewIntervalNanos = Math.max(1_000_000L, interval.toNanos());
    }

    void setExtractBusyRetryBaseMsForTest(long baseMs) {
        this.extractBusyRetryBaseMs = Math.max(1L, baseMs);
    }

    /**
     * Owner-only admission. Anyone else, or an unknown video, gets 404. Not DRAFT or a stale version is 409;
     * over {@link #maxAllowedCourseDurationMs()} is 409 ASR_DURATION_LIMIT and no job is created; an unconfigured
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
                var rows=db.queryForList("SELECT owner_id,source_version,status,duration_ms,content_sha256,has_audio,audio_stream_count FROM pf_public_video WHERE id=? FOR UPDATE",videoId);
                if(rows.size()!=1||((Number)rows.getFirst().get("owner_id")).longValue()!=owner)throw ApiError.missing();
                var row=rows.getFirst();
                if(((Number)row.get("source_version")).longValue()!=sourceVersion)throw ApiError.conflict("video source version changed");
                if(!"DRAFT".equals(row.get("status")))throw ApiError.conflict("video is not draft");
                if(((Number)row.get("duration_ms")).longValue()>maxAllowedCourseDurationMs())throw ApiError.conflict("ASR_DURATION_LIMIT");
                if(row.get("has_audio")!=null&&!truthy(row.get("has_audio")))throw ApiError.conflict("ASR_NO_AUDIO");
                if(row.get("audio_stream_count") instanceof Number count && count.intValue()>1)throw ApiError.conflict("ASR_MULTI_TRACK_UNSUPPORTED");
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
        long started = System.nanoTime();
        Path source = null;
        Run run = null;
        try {
            var job = db.queryForMap("SELECT j.media_id,j.owner_id,j.request_digest,v.duration_ms FROM pf_job j "
                    + "JOIN pf_public_video v ON v.id=j.media_id AND v.owner_id=j.owner_id "
                    + "WHERE j.id=? AND j.operation='VIDEO_ASR' AND j.subject_kind='PUBLIC_VIDEO'", claim.taskId());
            long duration = ((Number) job.get("duration_ms")).longValue();
            String requestDigest = job.get("request_digest") == null ? "" : String.valueOf(job.get("request_digest"));
            run = new Run(claim, (String) job.get("media_id"), ((Number) job.get("owner_id")).longValue(),
                    requestDigest, started, new ArrayList<>());
            if (duration <= 0 || duration > maxAllowedCourseDurationMs()) throw new DeepgramAsr.Failure("ASR_DURATION_LIMIT");
            for (var window : PipelineCheckpointStore.windows(duration, segmentedCourseEnabled)) {
                run.stages().add(WindowStage.pending(window));
            }
            if (!digest(claim.contentHash(), claim.mediaVersion()).equals(job.get("request_digest"))) {
                throw new DeepgramAsr.Failure("ASR_CONFIG_CHANGED");
            }
            source = temps.create();
            BooleanSupplier leaseLost = throttledLeaseLost(claim, null);
            String sourceHash = objects.copyToAndHash(claim.objectKey(), source, MediaService.MAX_CHUNKED_UPLOAD_BYTES,
                    () -> {
                        if (leaseLost.getAsBoolean()) throw new ClaimLost();
                    });
            if (!claim.contentHash().equals(sourceHash)) throw new DeepgramAsr.Failure("MEDIA_HASH_CHANGED");
            var details = probe.inspect(source, Duration.ofSeconds(12), () -> !leases.renew(claim, SUBJECT));
            if (((Number) details.get("audio_stream_count")).intValue() != 1) {
                throw new DeepgramAsr.Failure("ASR_MULTI_TRACK_UNSUPPORTED");
            }
            // FFmpeg already accounts for MP3 priming, unlike delayed audio in an MP4.
            long audioOffset = "MP3".equals(details.get("kind")) ? 0L : ((Number) details.get("audio_start_ms")).longValue();
            if (audioOffset < 0 || audioOffset >= duration) throw new DeepgramAsr.Failure("ASR_TIMELINE_INVALID");
            Transcription transcript = transcribe(run, source, audioOffset);
            beforeCommit.run();
            TerminalResult result = commit(run, transcript, duration);
            if (result == null) return;
            recordStageTrace(run, result);
            if (result.published() && !transcript.units().isEmpty()) {
                autoIndexNarrationUnits(run.videoId(), claim.mediaVersion());
            }
        } catch (Exception error) {
            String code = failureCode(error);
            log.warn("video_asr_failed task_id={} classification={}", claim.taskId(), code);
            try {
                if (run != null) failed(run, code);
                else leases.fail(claim, code, SUBJECT);
            } catch (RuntimeException settleError) {
                // Leave the claim recoverable when the terminal transaction itself failed.
                log.warn("video_asr_settle_failed task_id={} type={}", claim.taskId(), settleError.getClass().getSimpleName());
            }
        } finally {
            temps.cleanup(source, null);
        }
    }

    private Transcription transcribe(Run run, Path source, long audioOffset) throws Exception {
        var claim = run.claim();
        var windows = run.stages().stream().map(WindowStage::window).toList();
        var completed = checkpointStore == null ? Map.<Integer, PipelineCheckpointStore.ChunkCheckpoint>of()
                : checkpointStore.loadCompleted(claim.taskId(), OPERATION);
        Map<String, List<Map<String, Object>>> callsCache = new HashMap<>();
        Map<Integer, WindowResult> crossJobReused = Map.of();
        if (checkpointStore != null && completed.isEmpty() && !run.requestDigest().isBlank()) {
            crossJobReused = loadReusableFailedWindows(run, windows, audioOffset, callsCache);
        }
        List<TimedUtterance> all = new ArrayList<>();
        List<Unit> units = new ArrayList<>();
        WindowResult last = null;
        for (var window : windows) {
            if (!leases.renew(claim, SUBJECT)) throw new DeepgramAsr.Failure("ASR_CANCELLED");
            var cached = completed.get(window.index());
            var crossReused = cached == null ? crossJobReused.get(window.index()) : null;
            long at = run.elapsedMs();
            try {
                boolean reusedWindow;
                if (cached != null) {
                    last = restoreWindow(cached, window, audioOffset);
                    verifyReceipt(last, callsCache, run, window, claim.taskId(), false);
                    reusedWindow = true;
                } else if (crossReused != null) {
                    last = crossReused;
                    reusedWindow = true;
                } else {
                    last = transcribeWindow(run, source, audioOffset, window);
                    reusedWindow = false;
                }
                all.addAll(last.utterances());
                run.stages().set(window.index(), new WindowStage(window, "COMPLETED", reusedWindow,
                        last.callId(), last.attemptId(), last.ledgerState(), null,
                        reusedWindow ? at : last.atMs(),
                        reusedWindow ? run.elapsedMs() - at : last.durationMs(),
                        null, last.httpAttempts(), last.audioSecondsSent(),
                        last.providerDurationMs(), last.providerRequestId()));
                traceIfLive(run);
            } catch (Exception failure) {
                if ("PENDING".equals(run.stages().get(window.index()).status())) {
                    Integer attempts = failure instanceof DeepgramAsr.Failure f && f.httpAttempts() > 0
                            ? f.httpAttempts() : null;
                    run.stages().set(window.index(), new WindowStage(window, "FAILED", false, null, null, null,
                            failureCode(failure), at, run.elapsedMs() - at, null, attempts, null, null, null));
                }
                throw failure;
            }
        }
        if (last == null) throw new DeepgramAsr.Failure("ASR_DURATION_LIMIT");
        if (run.segmented()) {
            for (var segment : segmentedPlanner.mergeWindowSegments(windows, all)) {
                appendUnits(units, segment.unitKey(), segment.startMs(), segment.endMs(), segment.text());
            }
        } else {
            units.addAll(last.singleUnits());
        }
        return new Transcription(units, last.provider(), last.model());
    }

    private Map<Integer, WindowResult> loadReusableFailedWindows(
            Run run,
            List<TranscriptionWindow> windows,
            long audioOffset,
            Map<String, List<Map<String, Object>>> callsCache) {
        var claim = run.claim();
        String priorJobId = checkpointStore.findLatestReusableFailedJobId(
                run.ownerId(), run.videoId(), claim.mediaVersion(), run.requestDigest(), claim.taskId());
        if (priorJobId == null) {
            return Map.of();
        }
        var priorCompleted = checkpointStore.loadCompleted(priorJobId, OPERATION);
        if (priorCompleted.isEmpty()) {
            return Map.of();
        }
        Map<Integer, WindowResult> verified = new LinkedHashMap<>();
        for (var window : windows) {
            var cached = priorCompleted.get(window.index());
            if (cached == null) continue;
            try {
                WindowResult restored = restoreWindow(cached, window, audioOffset);
                verifyReceipt(restored, callsCache, run, window, priorJobId, ledger != null);
                String originJobId = restored.reusedFromJobId() != null ? restored.reusedFromJobId() : priorJobId;
                WindowResult adopted = new WindowResult(
                        restored.schema(), restored.provider(), restored.model(), restored.utterances(),
                        restored.callId(), restored.attemptId(), restored.ledgerState(),
                        0L, restored.atMs(), restored.durationMs(), restored.singleUnits(),
                        restored.httpAttempts(), restored.audioSecondsSent(),
                        restored.providerDurationMs(), restored.providerRequestId(), originJobId);
                verified.put(window.index(), adopted);
            } catch (DeepgramAsr.Failure invalid) {
                log.warn("video_asr_cross_job_reuse_skipped task_id={} prior_job_id={} window={} reason={}",
                        claim.taskId(), priorJobId, window.index(), invalid.code);
            }
        }
        if (verified.isEmpty()) {
            return Map.of();
        }
        boolean persisted = Boolean.TRUE.equals(tx.execute(status -> {
            if (!lockCurrent(run)) return false;
            for (var entry : verified.entrySet()) {
                var window = windows.get(entry.getKey());
                checkpointStore.saveCompleted(claim.taskId(), OPERATION, window.index(),
                        window.startMs(), window.endMs(), json(entry.getValue()));
            }
            return true;
        }));
        if (!persisted) {
            throw new ClaimLost();
        }
        log.info("video_asr_reused_failed_checkpoints task_id={} prior_job_id={} reused_windows={}",
                claim.taskId(), priorJobId, verified.size());
        return verified;
    }

    private WindowResult transcribeWindow(Run run, Path source, long audioOffset, TranscriptionWindow window) throws Exception {
        JobLease.Claim claim = run.claim();
        long firstSample = Math.max(audioOffset, window.startMs());
        if (firstSample >= window.endMs()) {
            var silent = new WindowResult(1, "", "", List.of(), null, null, null, claim.epoch(),
                    run.elapsedMs(), 0, List.of(), 0, 0.0, null, null, null);
            if (!saveWindowWithLedger(run, window, silent, null)) throw new DeepgramAsr.Failure("ASR_CANCELLED");
            return silent;
        }
        double audioSecondsSent = roundSeconds(window.endMs() - firstSample);
        Path wav = temps.create();
        try {
            Duration remainingBeforeExtract = remainingBudget(claim, run.startedNanos(), run.segmented() ? 15 : 20);
            Duration extractBudget = AudioExtract.computeExtractBudget(
                    remainingBeforeExtract, Math.max(1L, window.endMs() - window.startMs()));
            extractWindowWithRetry(run, source, wav, window, extractBudget);
            Duration budget = remainingBudget(claim, run.startedNanos(), run.segmented() ? 15 : 20);
            Dispatch dispatch = startWindow(run, window);
            long at = run.elapsedMs();
            run.stages().set(window.index(), stage(window, "RUNNING", dispatch, null, at, 0, null, audioSecondsSent));
            traceIfLive(run);
            try {
                var response = asr.transcribe(wav, budget, throttledLeaseLost(claim, dispatch),
                        window.endMs() - firstSample, true);
                var result = mapWindow(run, window, firstSample, audioSecondsSent, response, dispatch, at);
                if (!saveWindowWithLedger(run, window, result, dispatch)) {
                    markUnknown(dispatch, "CLAIM_LOST_BEFORE_COMMIT");
                    throw new DeepgramAsr.Failure("ASR_CANCELLED");
                }
                return result;
            } catch (Exception error) {
                String code = failureCode(error);
                if (!"ASR_CANCELLED".equals(code)) {
                    if (!(error instanceof DeepgramAsr.Failure)) code = "PROVIDER_OUTCOME_UNKNOWN";
                    Integer httpAttempts = error instanceof DeepgramAsr.Failure f ? f.httpAttempts() : null;
                    String status = isUnknownOutcome(error, code) ? "UNKNOWN" : "FAILED";
                    var stage = stage(window, status, dispatch, code, at, run.elapsedMs() - at,
                            httpAttempts, audioSecondsSent);
                    run.stages().set(window.index(), stage);
                    markUnknown(dispatch, code);
                    saveFailureStateIfLive(run, stage);
                    traceIfLive(run);
                    throw new DeepgramAsr.Failure(code, httpAttempts == null ? 0 : httpAttempts);
                }
                throw error;
            }
        } finally {
            temps.cleanup(wav, null);
        }
    }

    private void extractWindowWithRetry(Run run, Path source, Path wav, TranscriptionWindow window,
            Duration extractBudget) throws Exception {
        JobLease.Claim claim = run.claim();
        long extractDuration = run.segmented() ? window.endMs() - window.startMs() : 0L;
        for (int retry = 0; ; retry++) {
            try {
                AudioExtract.toWavWindow(mediaProcessGuard, ffmpeg, source, wav, window.startMs(),
                        extractDuration, asr.multichannel(), extractBudget, throttledLeaseLost(claim, null));
                return;
            } catch (ApiError busy) {
                if (busy.getStatusCode().value() != 429 || retry >= MAX_EXTRACT_BUSY_RETRIES) {
                    throw busy;
                }
                if (!leases.renew(claim, SUBJECT)) {
                    throw new DeepgramAsr.Failure("ASR_CANCELLED");
                }
                long baseMs = extractBusyRetryBaseMs;
                long sleepMs = Math.min(2_000L, baseMs + retry * Math.max(1L, baseMs / 2L));
                log.info("video_asr_extract_busy_retry task_id={} window={} retry={} backoff_ms={}",
                        claim.taskId(), window.index(), retry + 1, sleepMs);
                sleepWithLease(claim, sleepMs);
                remainingBudget(claim, run.startedNanos(), run.segmented() ? 15 : 20);
            }
        }
    }

    private void sleepWithLease(JobLease.Claim claim, long totalMs) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(totalMs);
        while (true) {
            long leftMs = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime());
            if (leftMs <= 0L) {
                break;
            }
            Thread.sleep(Math.min(250L, leftMs));
            if (Thread.currentThread().isInterrupted()) {
                throw new DeepgramAsr.Failure("ASR_CANCELLED");
            }
        }
        if (!leases.renew(claim, SUBJECT)) {
            throw new DeepgramAsr.Failure("ASR_CANCELLED");
        }
    }

    private BooleanSupplier throttledLeaseLost(JobLease.Claim claim, @Nullable Dispatch dispatch) {
        long intervalNanos = leaseRenewIntervalNanos;
        AtomicLong nextRenewNanos = new AtomicLong(System.nanoTime() + intervalNanos);
        AtomicBoolean lost = new AtomicBoolean(false);
        return () -> {
            if (lost.get() || Thread.currentThread().isInterrupted()) {
                return true;
            }
            long now = System.nanoTime();
            long scheduled = nextRenewNanos.get();
            if (now - scheduled < 0L) {
                return false;
            }
            if (!nextRenewNanos.compareAndSet(scheduled, now + intervalNanos)) {
                return lost.get();
            }
            boolean jobAlive = leases.renew(claim, SUBJECT);
            boolean ledgerAlive = dispatch == null || ledger == null
                    || ledger.renewLease(dispatch.callId(), dispatch.attemptId(), dispatch.fence(), LEDGER_LEASE);
            if (!jobAlive || !ledgerAlive) {
                lost.set(true);
                return true;
            }
            return false;
        };
    }

    private static double roundSeconds(long millis) {
        return Math.max(0L, millis) / 1000.0;
    }

    private static WindowStage stage(TranscriptionWindow window, String status, @Nullable Dispatch dispatch,
            @Nullable String code, long at, long elapsed,
            @Nullable Integer httpAttempts, @Nullable Double audioSecondsSent) {
        String state = code == null ? "DISPATCHING" : "UNKNOWN";
        return new WindowStage(window, status, false, dispatch == null ? null : dispatch.callId(),
                dispatch == null ? null : dispatch.attemptId(), dispatch == null ? null : state, code, at, elapsed,
                null, httpAttempts, audioSecondsSent, null, null);
    }

    private WindowResult mapWindow(Run run, TranscriptionWindow window, long firstSample, double audioSecondsSent,
            DeepgramAsr.Result response, @Nullable Dispatch dispatch, long at) throws DeepgramAsr.Failure {
        List<TimedUtterance> utterances = new ArrayList<>();
        List<Unit> singleUnits = List.of();
        if (run.segmented()) {
            for (var segment : response.segments()) {
                long start = firstSample + segment.startMs();
                long end = Math.min(window.endMs(), firstSample + segment.endMs());
                if (start < firstSample || start >= end) throw new DeepgramAsr.Failure("ASR_TIME_INVALID");
                utterances.add(new TimedUtterance(window.index(), start, end, segment.text()));
            }
        } else {
            singleUnits = toUnits(response.segments(), firstSample, window.endMs());
        }
        return new WindowResult(1, response.provider(), response.model(), utterances,
                dispatch == null ? null : dispatch.callId(), dispatch == null ? null : dispatch.attemptId(),
                dispatch == null ? null : "COMMITTED", run.claim().epoch(), at, run.elapsedMs() - at, singleUnits,
                response.httpAttempts(), audioSecondsSent, response.providerDurationMs(),
                response.providerRequestId(), null);
    }

    private static Duration remainingBudget(JobLease.Claim claim, long startedNanos, int reserveSeconds)
            throws DeepgramAsr.Failure {
        Duration left = claim.remaining().minusNanos(System.nanoTime() - startedNanos).minusSeconds(reserveSeconds);
        if (left.isNegative() || left.isZero()) throw new DeepgramAsr.Failure("ASR_TIMEOUT");
        return left;
    }

    private WindowResult restoreWindow(PipelineCheckpointStore.ChunkCheckpoint cached,
            SegmentedNarrationPlanner.TranscriptionWindow window, long audioOffset) throws DeepgramAsr.Failure {
        // Legacy checkpoints lack the corrected timestamp convention. Do not silently re-bill an
        // already dispatched window or bind an old time range to the current course.
        if (cached.startMs() != window.startMs() || cached.endMs() != window.endMs() || cached.unitsJson() == null) {
            throw new DeepgramAsr.Failure("ASR_CONFIG_CHANGED");
        }
        WindowResult saved;
        try {
            saved = mapper.readValue(cached.unitsJson(), WindowResult.class);
        } catch (com.fasterxml.jackson.core.JsonProcessingException invalid) {
            throw new DeepgramAsr.Failure("ASR_CONFIG_CHANGED");
        }
        if (saved == null || saved.schema() != 1 || saved.utterances() == null
                || saved.provider() == null || saved.model() == null
                || (audioOffset < window.endMs() && (saved.provider().isBlank() || saved.model().isBlank()))) {
            throw new DeepgramAsr.Failure("ASR_CONFIG_CHANGED");
        }
        for (var unit : saved.utterances()) {
            if (unit == null || unit.windowIndex() != window.index()
                    || unit.startMs() < Math.max(audioOffset, window.startMs())
                    || unit.startMs() >= unit.endMs() || unit.endMs() > window.endMs()
                    || unit.text() == null || unit.text().isBlank() || unit.text().length() > 10_000) {
                throw new DeepgramAsr.Failure("ASR_CONFIG_CHANGED");
            }
        }
        return saved;
    }

    private void verifyReceipt(WindowResult result, Map<String, List<Map<String, Object>>> callsCache, Run run,
            TranscriptionWindow window, String defaultJobId, boolean requireReceipt) throws DeepgramAsr.Failure {
        if (!run.segmented()) {
            if (result.singleUnits() == null) throw new DeepgramAsr.Failure("ASR_CONFIG_CHANGED");
            for (Unit unit : result.singleUnits()) {
                if (unit == null || unit.startMs() < 0 || unit.endMs() > window.endMs() || unit.startMs() >= unit.endMs()
                        || unit.key() == null || !unit.key().matches("asr:seg-[0-9]+(#[0-9]+)?")
                        || unit.text() == null || unit.text().isBlank() || unit.text().length() > MAX_UNIT_CHARS) {
                    throw new DeepgramAsr.Failure("ASR_CONFIG_CHANGED");
                }
            }
        }
        // Versioned checkpoints created before job-bound receipts have no call identifiers.
        if (result.callId() == null && result.attemptId() == null && result.ledgerState() == null) {
            if (requireReceipt) {
                throw new DeepgramAsr.Failure("ASR_CONFIG_CHANGED");
            }
            return;
        }
        String receiptJobId = result.reusedFromJobId() != null ? result.reusedFromJobId() : defaultJobId;
        List<Map<String, Object>> calls = callsCache.computeIfAbsent(receiptJobId,
                jobId -> callsByJob(run.ownerId(), jobId));
        String hash = requestHash(receiptJobId, window.index(), window.startMs(), window.endMs(),
                asr.configVersion(), run.ownerId());
        if (!"COMMITTED".equals(result.ledgerState()) || result.callId() == null || result.attemptId() == null
                || calls.stream().noneMatch(call -> result.callId().equals(call.get("call_id"))
                        && result.attemptId().equals(call.get("attempt_id")) && "COMMITTED".equals(call.get("state"))
                        && hash.equals(call.get("request_sha256")))) {
            throw new DeepgramAsr.Failure("ASR_CONFIG_CHANGED");
        }
    }

    private boolean lockCurrent(Run run) {
        var video = lockVideo(run.videoId());
        var job = lockJob(run.claim());
        return subjectChange(video, run.claim()) == null && ownsLiveClaim(job, run.claim());
    }

    @Nullable
    private Dispatch startWindow(Run run, TranscriptionWindow window) {
        var claim = run.claim();
        return tx.execute(status -> {
            if (!lockCurrent(run)) throw new ClaimLost();
            if (ledger != null) {
                ledger.recoverBeforeRetry(claim.taskId(), run.ownerId(), "ASR");
            }
            var dispatch = beginDispatch(run.ownerId(), claim.taskId(), claim.epoch(), window.index(), window.startMs(),
                    window.endMs(), asr.configVersion());
            if (checkpointStore != null) {
                Map<String, Object> meta = new LinkedHashMap<>();
                meta.put("schema", 1);
                meta.put("call_id", dispatch == null ? null : dispatch.callId());
                meta.put("attempt_id", dispatch == null ? null : dispatch.attemptId());
                meta.put("epoch", claim.epoch());
                checkpointStore.saveState(claim.taskId(), OPERATION, window.index(), window.startMs(), window.endMs(),
                        "RUNNING", json(meta));
            }
            return dispatch;
        });
    }

    private static final class ClaimLost extends RuntimeException {}

    private boolean saveWindowWithLedger(Run run, TranscriptionWindow window, WindowResult result,
            @Nullable Dispatch dispatch) {
        String payload = json(result);
        String usageStatus = result.providerDurationMs() != null ? "REPORTED" : "UNKNOWN";
        return Boolean.TRUE.equals(tx.execute(status -> {
            if (!lockCurrent(run)) return false;
            if (checkpointStore != null) {
                checkpointStore.saveCompleted(run.claim().taskId(), OPERATION, window.index(), window.startMs(), window.endMs(), payload);
            }
            if (dispatch != null && !ledger.stageAndCommitCall(dispatch.callId(), dispatch.attemptId(), dispatch.fence(),
                    usageStatus, null, null, null, "deepgram", null, (int) Math.min(Integer.MAX_VALUE, result.durationMs()), 1)) {
                throw new IllegalStateException("window receipt rejected");
            }
            return true;
        }));
    }

    private void saveFailureStateIfLive(Run run, WindowStage stage) {
        if (checkpointStore == null) return;
        var window = stage.window();
        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("schema", 1);
        meta.put("call_id", stage.callId());
        meta.put("attempt_id", stage.attemptId());
        meta.put("ledger_state", stage.ledgerState());
        meta.put("failure_code", stage.failureCode());
        meta.put("retryable", true);
        meta.put("duration_ms", stage.durationMs());
        if (stage.httpAttempts() != null) meta.put("http_attempts", stage.httpAttempts());
        if (stage.audioSecondsSent() != null) meta.put("audio_seconds_sent", stage.audioSecondsSent());
        tx.executeWithoutResult(status -> {
            if (lockCurrent(run)) {
                checkpointStore.saveState(run.claim().taskId(), OPERATION, window.index(), window.startMs(), window.endMs(),
                        stage.status(), json(meta));
            }
        });
    }

    private String json(Object value) {
        try {
            return mapper.writeValueAsString(value);
        } catch (com.fasterxml.jackson.core.JsonProcessingException error) {
            throw new IllegalStateException("cannot serialize narration state", error);
        }
    }

    void addProgress(Map<String, Object> view, String taskId, long durationMs) {
        if (!segmentedCourseEnabled || checkpointStore == null || durationMs <= SegmentedNarrationPlanner.DEFAULT_WINDOW_MS
                || durationMs > maxAllowedCourseDurationMs() || !"RUNNING".equals(view.get("status"))) return;
        int total = segmentedPlanner.plan(SegmentedNarrationPlanner.Track.PUBLIC_COURSE, durationMs).windows().size();
        int completed = checkpointStore.completedCount(taskId, OPERATION);
        if (completed <= total) {
            view.put("window_progress", Map.of("total", total, "completed", completed));
        }
    }

    /** Adds the authoritative window, publication and ledger projections to a task view. */
    void enrichTaskView(Map<String, Object> view, String taskId, long ownerId, @Nullable Long currentDurationMs) {
        if (currentDurationMs != null) addProgress(view, taskId, currentDurationMs);
        long epoch = view.get("epoch") instanceof Number number ? number.longValue() : 0;
        var windows = PipelineCheckpointStore.windows(currentDurationMs, segmentedCourseEnabled);
        var snapshot = PipelineCheckpointStore.readNarration(mapper, checkpointStore, taskId,
                String.valueOf(view.get("status")), (JsonNode) view.get("result"), windows, epoch, callsByJob(ownerId, taskId));
        snapshot.addTo(view, taskId);
    }

    private List<Map<String, Object>> callsByJob(long ownerId, String taskId) {
        return ledger == null ? List.of() : ledger.callsByJob(ownerId, taskId);
    }

    private static String requestHash(String jobId, int index, long start, long end, String model, long owner) {
        return TranscriptService.hash(jobId + "|" + index + "|" + start + "-" + end + "|" + model + "|" + owner);
    }

    @Nullable private Dispatch beginDispatch(long ownerId, String jobId, long epoch, int windowIndex,
            long startMs, long endMs, String model) {
        if (ledger == null) return null;
        ledger.ensureBudget(ownerId, "ASR", 1_000_000L);
        String attempt = UUID.randomUUID().toString();
        String requestSha256 = requestHash(jobId, windowIndex, startMs, endMs, model, ownerId);
        String call = ledger.prepareCall(ownerId, "ASR", jobId, attempt, epoch, 1, requestSha256, "deepgram", model);
        if (!ledger.markDispatching(call, attempt, epoch, LEDGER_LEASE)) {
            ledger.releasePreparedOrFailedBeforeDispatch(call, attempt, epoch, "DISPATCH_NOT_GRANTED");
            throw new IllegalStateException("dispatch not granted");
        }
        return new Dispatch(call, attempt, epoch, windowIndex);
    }

    private void markUnknown(@Nullable Dispatch dispatch, String code) {
        if (dispatch != null && ledger != null) {
            ledger.markUnknown(dispatch.callId(), dispatch.attemptId(), dispatch.fence(), code);
        }
    }

    @Nullable
    private TerminalResult commit(Run run, Transcription transcript, long duration) {
        var claim = run.claim();
        String videoId = run.videoId();
        var units = transcript.units();
        return tx.execute(status -> {
            var video = lockVideo(videoId);
            var job = lockJob(claim);
            if (!ownsLiveClaim(job, claim) || subjectChange(video, claim) != null) {
                return settleFailureLocked(run, video, job, STATE_CHANGED);
            }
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
            var result = terminalResult(run, transcript, null);
            // The subject-joined publish re-checks DRAFT, version, epoch, token and lease in one statement;
            // zero rows rolls the units and the coverage back with it.
            if (!leases.publish(claim, result.json(), SUBJECT)) {
                throw new IllegalStateException("claim changed during narration publication");
            }
            if (checkpointStore != null) checkpointStore.clear(claim.taskId(), OPERATION);
            return result;
        });
    }

    private TerminalResult terminalResult(Run run, @Nullable Transcription transcript, @Nullable String failureCode) {
        var claim = run.claim();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("video_id", run.videoId());
        body.put("source_version", claim.mediaVersion());
        if (transcript != null) {
            body.put("coverage", transcript.units().isEmpty() ? "NO_SPEECH" : "SUCCEEDED");
            body.put("unit_count", transcript.units().size());
            body.put("provider", transcript.provider());
            body.put("model", transcript.model());
        } else {
            body.put("failure_code", failureCode);
        }
        var snapshot = PipelineCheckpointStore.snapshot(run.stages(), transcript == null ? "FAILED" : "SUCCEEDED",
                callsByJob(run.ownerId(), claim.taskId()));
        snapshot.addTo(body, claim.taskId());
        return new TerminalResult(json(body), snapshot.stages(), failureCode);
    }

    private void traceIfLive(Run run) {
        if (attemptTraces == null && traceStudio == null) return;
        try {
            if (Boolean.TRUE.equals(tx.execute(status -> lockCurrent(run)))) recordStageTrace(run, null);
        } catch (RuntimeException failure) {
            log.warn("video_asr_trace_check_failed task_id={} type={}", run.claim().taskId(), failure.getClass().getSimpleName());
        }
    }

    private void recordStageTrace(Run run, @Nullable TerminalResult terminal) {
        if (attemptTraces == null && traceStudio == null) return;
        String taskId = run.claim().taskId();
        long totalMs = run.elapsedMs();
        var spans = TraceStudioService.narrationSpans(terminal == null ? run.stages() : terminal.stages(),
                terminal != null && terminal.published(), totalMs, terminal == null ? null : terminal.failureCode());
        if (attemptTraces != null) {
            try {
                attemptTraces.recordInlineSpans(taskId, taskId, run.ownerId(), OPERATION, spans);
            } catch (Exception failure) {
                log.warn("video_asr_trace_write_failed task_id={} type={}", taskId, failure.getClass().getSimpleName());
            }
        }
        if (traceStudio == null) return;
        try {
            traceStudio.recordMetrics(new TraceStudioService.AttemptMetricsInput(taskId, run.ownerId(), OPERATION,
                    null, totalMs, null, null, null, null, "UNREPORTED", null));
        } catch (RuntimeException failure) {
            log.warn("video_asr_metrics_failed task_id={} type={}", taskId, failure.getClass().getSimpleName());
        }
        try {
            traceStudio.cacheInlineSpans(run.ownerId(), taskId, OPERATION, spans);
        } catch (RuntimeException failure) {
            log.warn("video_asr_trace_cache_failed task_id={} type={}", taskId, failure.getClass().getSimpleName());
        }
    }

    private static String failureCode(Exception error) {
        if (error instanceof ClaimLost) return "ASR_CANCELLED";
        if (error instanceof DeepgramAsr.Failure failure) return WindowStage.safeCode(failure.code);
        return "VIDEO_ASR_FAILED";
    }

    private static boolean isUnknownOutcome(Exception error, String code) {
        if (!(error instanceof DeepgramAsr.Failure)) return true;
        return Set.of("ASR_TIMEOUT", "ASR_NETWORK", "ASR_RETRY_EXHAUSTED",
                "PROVIDER_OUTCOME_UNKNOWN", "ASR_MALFORMED", "ASR_RESPONSE_SIZE").contains(code);
    }

    /**
     * S2 best-effort post-commit indexing: builds coverage-gated embeddings for the committed ASR
     * narration units of this version without ever rolling back or blocking the completed transcript.
     */
    void autoIndexNarrationUnits(String videoId,long sourceVersion) {
        if(vectorRetriever==null)return;
        try {
            var rows=db.queryForList("SELECT id,start_ms,end_ms,source_type,text_content FROM pf_video_segment "
                    +"WHERE video_id=? AND source_version=? AND source_type='NARRATION' AND "
                    + VideoSegmentOrigin.QUOTABLE_SQL + " ORDER BY start_ms,id",videoId,sourceVersion);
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
    private void failed(Run run, String code) {
        var result = tx.execute(status -> {
            var video = lockVideo(run.videoId());
            return settleFailureLocked(run, video, lockJob(run.claim()), code);
        });
        if (result != null) recordStageTrace(run, result);
    }

    @Nullable
    private TerminalResult settleFailureLocked(Run run, Map<String, Object> video, Map<String, Object> job, String code) {
        var claim = run.claim();
        if (!ownsLease(job, claim)) return null;
        TerminalResult result;
        if (truthy(job.get("cancel_requested"))) {
            if (leases.cancelBranch(claim, SUBJECT) != 1) return null;
            result = terminalResult(run, null, "CANCELLED");
            db.update("UPDATE pf_job SET result_json=? WHERE id=? AND epoch=? AND status='CANCELLED'",
                    result.json(), claim.taskId(), claim.epoch());
            if (checkpointStore != null) checkpointStore.clear(claim.taskId(), OPERATION);
        } else {
            String refusal = subjectChange(video, claim);
            if (refusal == null) {
                cover(run.videoId(), claim.mediaVersion(), ((Number) video.get("duration_ms")).longValue(),
                        "FAILED", code, claim.taskId());
            }
            String reason = refusal == null ? code : refusal;
            result = terminalResult(run, null, reason);
            if (db.update("UPDATE pf_job SET status='FAILED',failure_code=?,result_json=?,lease_until=NULL,claim_token=NULL,updated_at=NOW(3) "
                    + "WHERE id=? AND epoch=? AND claim_token=? AND status='RUNNING' AND lease_until>NOW(3) "
                    + "AND deadline_at>NOW(3) AND cancel_requested=FALSE AND subject_kind='PUBLIC_VIDEO'",
                    reason, result.json(), claim.taskId(), claim.epoch(), claim.token()) != 1) {
                throw new IllegalStateException("claim changed while settling a narration job");
            }
            if (checkpointStore != null) {
                if (refusal != null || "ASR_CONFIG_CHANGED".equals(reason)) {
                    checkpointStore.clear(claim.taskId(), OPERATION);
                } else {
                    checkpointStore.clearIncomplete(claim.taskId(), OPERATION);
                }
            }
        }
        return result;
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
        return ownsLease(job, claim) && !truthy(job.get("cancel_requested"));
    }
    private static boolean ownsLease(Map<String,Object> job,JobLease.Claim claim) {
        return job!=null&&"RUNNING".equals(job.get("status"))&&((Number)job.get("epoch")).longValue()==claim.epoch()
                &&claim.token().equals(job.get("claim_token"))
                &&truthy(job.get("live"))&&truthy(job.get("deadline_live"));
    }
    private static String subjectChange(Map<String,Object> video,JobLease.Claim claim) {
        if(video==null)return STATE_CHANGED;
        if(((Number)video.get("source_version")).longValue()!=claim.mediaVersion())return VERSION_CHANGED;
        if(!"DRAFT".equals(video.get("status")))return STATE_CHANGED;
        return null;
    }
    private void cover(String videoId,long version,long duration,String status,String failureCode,String jobId) {
        db.update("INSERT INTO pf_video_unit(video_id,source_version,modality,unit_key,start_ms,end_ms,status,failure_code,job_id) VALUES(?,?,?,?,0,?,?,?,?) AS fresh "
                + "ON DUPLICATE KEY UPDATE start_ms=fresh.start_ms,end_ms=fresh.end_ms,status=fresh.status,failure_code=fresh.failure_code,job_id=fresh.job_id,updated_at=NOW(3)",
                videoId,version,MODALITY,COVERAGE_KEY,duration,status,failureCode,jobId);
    }
    private static boolean truthy(Object value) {return Boolean.TRUE.equals(value)||value instanceof Number number&&number.intValue()==1;}

    /** Owner-only coverage of one current, not withdrawn version, plus its latest narration job. */
    Map<String,Object> units(String videoId,long owner,long sourceVersion) {
        var rows=db.queryForList("SELECT owner_id,source_version,status,audio_stream_count FROM pf_public_video WHERE id=?",videoId);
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
        out.put("asr_max_duration_ms",maxAllowedCourseDurationMs());
        out.put("asr_configured",asr.configured());
        out.put("audio_stream_count",rows.getFirst().get("audio_stream_count"));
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
            appendUnits(units, "asr:" + segment.id(), start, end, text);
        }
        return units;
    }

    private static void appendUnits(List<Unit> units, String key, long start, long end, String text)
            throws DeepgramAsr.Failure {
        List<String> pieces = split(text);
        int count = pieces.size();
        long span = end - start;
        if (span < count) throw new DeepgramAsr.Failure("ASR_TIME_INVALID");
        for (int index = 0; index < count; index++) {
            String partKey = count == 1 ? key : key + "#" + (index + 1);
            units.add(new Unit(partKey, start + span * index / count, start + span * (index + 1) / count, pieces.get(index)));
        }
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
