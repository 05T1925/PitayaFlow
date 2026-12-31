package dev.pitayaflow.backend;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.pitayaflow.backend.evidence.EvidenceVerificationService;
import dev.pitayaflow.backend.evidence.SentenceClaimAuditService;
import dev.pitayaflow.backend.evidence.SentenceClaimAuditService.CitedSegment;
import dev.pitayaflow.backend.evidence.VideoQaGrounding;
import dev.pitayaflow.backend.evidence.VideoQaVocabulary;
import dev.pitayaflow.backend.evidence.VideoQaVocabulary.SubjectRequirement;
import dev.pitayaflow.backend.resilience.QueueAdmissionService;
import dev.pitayaflow.backend.resilience.QuotaGuardService;
import dev.pitayaflow.backend.resilience.DurableCallLedgerService;
import dev.pitayaflow.backend.retrieval.HybridRetrievalService;
import dev.pitayaflow.backend.retrieval.RetrievalPort;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Instant;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.web.context.WebServerInitializedEvent;
import org.springframework.context.event.EventListener;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * PF-LV-13: a learner's question about one published video, answered by the {@code video-qa} DSH
 * scenario with exactly one tool ({@code read_video_units}), and published only through program gates.
 *
 * <ul>
 *   <li><b>Admission</b> ({@link #accept}): signed-in user, PUBLISHED video at the requested version,
 *       question 1..200 characters, at most 2 running questions per user ({@code QA_BUSY}), at most 5
 *       turns per thread ({@code THREAD_FULL}); a replayed idempotency key returns the same job before
 *       any of those limits is applied. Job, policy snapshot, turn and outbox row are one transaction.</li>
 *   <li><b>Tool</b> ({@link #authorized}): without {@code query} the window is the QUESTION-mode top
 *       {@code top-hits} (default 5) of {@link VideoSearchService} plus {@code neighbours} (default 3)
 *       text neighbours on each side, merged, in time order, paged at {@code char-budget} characters
 *       with a unit-id cursor ({@link TranscriptWindow}). All three are configuration. With
 *       {@code query} the same window is built for the model's own words, at most twice per attempt
 *       ({@code QUERY_BUDGET_EXCEEDED} after that). Only narration and successful OCR units of this video and version are
 *       served; INTERACTION and danmu never are. Every served id joins the attempt's served set, in this
 *       JVM. A focused thread limits all reads to overlapping units of its selected time interval
 *       and ranks them locally. No full-video fallback, even for a model-supplied query.</li>
 *   <li><b>Publication</b>: {@link VideoQaDraft} gates the draft; the turn and the job are written in
 *       one transaction that re-checks the video (PUBLISHED, same version), the job (epoch, token, lease)
 *       and the grant (READY). It locks the video row shared, then the turn, then the job, and never the
 *       statistics row (S3-03 R3).</li>
 *   <li><b>Feedback</b> ({@link #feedback}) locks the video row shared, then the turn, then inserts; so every
 *       path that writes question rows takes the video row first, like withdraw.</li>
 * </ul>
 */
@Service
final class VideoQaService {
    private static final Logger log=LoggerFactory.getLogger(VideoQaService.class);
    static final String OPERATION="VIDEO_QA",RULE="video-qa-2",TOOL="read-video-units-2";
    private static final String TEXT_UNITS = " WHERE video_id=? AND source_version=? AND TRIM(text_content)<>'' "
            + "AND " + VideoSegmentOrigin.QUOTABLE_SQL + " AND (source_type='NARRATION' OR origin='OCR')";
    // Covers a full 20,000-cue VTT plus observations; do not silently discard the end of a course.
    private static final int MAX_COURSE_UNITS = 32_768;
    private static final int MAX_COURSE_TEXT_BYTES = 4 * 1024 * 1024;
    // Include an earlier segment if it is still active, and instantaneous OCR at the left edge.
    private static final String OVERLAP = " AND start_ms<? AND ((source_type='NARRATION' AND end_ms>?) OR start_ms>=?) ";
    private static final String FOCUS_FIELDS = ",h.focus_start_ms,h.focus_end_ms";
    /** Window defaults (LV-02 WIN: w=3 covers 0.867 of the gold units); configurable like the char budget. */
    static final int DEFAULT_TOP_HITS=5,DEFAULT_NEIGHBOURS=3,MAX_TOP_HITS=20,MAX_NEIGHBOURS=10;
    static final int MAX_QUESTION_CHARS=200,MAX_QUERY_CHARS=100,MAX_TURNS=5,MAX_ACTIVE=2;
    static final Set<String> VERDICTS=Set.of("HELPFUL","WRONG_EVIDENCE","NOT_HELPFUL");
    /** Failure codes in the order they are recognised in an exception message. */
    private static final List<String> CODES=List.of("QA_CITATION_FOREIGN","INVALID_DRAFT_STRUCTURE","VIDEO_VERSION_CHANGED","VIDEO_WITHDRAWN",
            "EVIDENCE_NOT_READ","MODEL_CALL_LIMIT","TOOL_CALL_LIMIT","TOOL_EVIDENCE_TOO_LARGE","OUTPUT_LIMIT","EXECUTION_DEADLINE","EXECUTION_CANCELLED",
            "EXECUTION_CLEANUP_FAILED","EXECUTION_AUDIT_MISSING","EXECUTION_ENVELOPE_INVALID","EXECUTION_POLICY_INVALID",
            "UNKNOWN_SCENARIO_MODE","PROVIDER_CREDENTIAL_MISSING","TOOL_REGISTRATION_MISMATCH","POLICY_SNAPSHOT_INVALID");

    private final JdbcTemplate db;private final TransactionTemplate tx;private final ObjectMapper mapper;
    private final JobLease leases;private final AgentService bridge;private final PolicySnapshots policies;
    private final SentenceClaimAuditService sentenceAudit;
    private final VideoSearchService search;private final VideoQaDraft draft;
    private final String dshSource,mode,scenario;private final boolean scriptedEnabled;private final int deadlineSeconds,charBudget,topHits,neighbours;
    @Nullable private final QueueAdmissionService queueAdmission;@Nullable private final QuotaGuardService quotaGuard;
    @Nullable private final HybridRetrievalService hybridRetrieval;private final boolean hybridRetrievalEnabled;
    @Nullable private final DurableCallLedgerService ledger;
    private static final Duration LEDGER_LEASE = Duration.ofSeconds(30);
    private record Dispatch(String callId,String attemptId,long fence) {}
    /** Bounded windows and served ids live only until this JVM finishes the owning attempt. */
    private final Map<String,ReadAttempt> attempts=new ConcurrentHashMap<>();
    private volatile int localPort;
    private volatile Path promptCapture;

    private record Input(String jobId,long owner,String videoId,long version,long evidenceRevision,String contentSha,String threadId,int turnNo,String question,@Nullable VideoQaFocus focus) {}
    record Window(List<Map<String,Object>> units,List<String> hits) {}

    @Autowired VideoQaService(JdbcTemplate db,TransactionTemplate tx,ObjectMapper mapper,JobLease leases,AgentService bridge,PolicySnapshots policies,
            VideoSearchService search,VideoQaDraft draft,
            @Value("${pf.agent.dsh-source:}") String dshSource,
            @Value("${pf.video-qa.mode:video-qa}") String mode,
            @Value("${pf.video-qa.scenario:success}") String scenario,
            @Value("${pf.video-qa.scripted-enabled:false}") boolean scriptedEnabled,
            @Value("${pf.video-qa.deadline-seconds:180}") int deadlineSeconds,
            @Value("${pf.video-qa.char-budget:24000}") int charBudget,
            @Value("${pf.video-qa.top-hits:5}") int topHits,
            @Value("${pf.video-qa.neighbours:3}") int neighbours,
            @Nullable QueueAdmissionService queueAdmission,@Nullable QuotaGuardService quotaGuard,
            @Nullable HybridRetrievalService hybridRetrieval,
            @Value("${pf.video-qa.hybrid-retrieval-enabled:false}") boolean hybridRetrievalEnabled,
            @Nullable DurableCallLedgerService ledger, SentenceClaimAuditService sentenceAudit) {
        this.sentenceAudit = sentenceAudit;
        this.db=db;this.tx=tx;this.mapper=mapper;this.leases=leases;this.bridge=bridge;this.policies=policies;this.search=search;this.draft=draft;
        if(!OPERATION.equals(policies.operationForMode(mode)))throw new IllegalArgumentException("pf.video-qa.mode must name a VIDEO_QA scenario mode");
        if(deadlineSeconds<60||deadlineSeconds>900)throw new IllegalArgumentException("pf.video-qa.deadline-seconds must be between 60 and 900");
        if(charBudget<1||charBudget>1_000_000)throw new IllegalArgumentException("pf.video-qa.char-budget must be between 1 and 1000000");
        requireWindow(topHits,neighbours);
        this.dshSource=dshSource;this.mode=mode;this.scenario=scenario;this.scriptedEnabled=scriptedEnabled;
        this.deadlineSeconds=deadlineSeconds;this.charBudget=charBudget;this.topHits=topHits;this.neighbours=neighbours;
        this.queueAdmission=queueAdmission;this.quotaGuard=quotaGuard;
        this.hybridRetrieval=hybridRetrieval;this.hybridRetrievalEnabled=hybridRetrievalEnabled;
        this.ledger=ledger;
    }
    /** Non-Spring integration harnesses use the same evidence rule file. */
    VideoQaService(JdbcTemplate db,TransactionTemplate tx,ObjectMapper mapper,JobLease leases,AgentService bridge,PolicySnapshots policies,
            VideoSearchService search,VideoQaDraft draft,String dshSource,String mode,String scenario,boolean scriptedEnabled,
            int deadlineSeconds,int charBudget,int topHits,int neighbours,
            @Nullable QueueAdmissionService queueAdmission,@Nullable QuotaGuardService quotaGuard,
            @Nullable HybridRetrievalService hybridRetrieval, boolean hybridRetrievalEnabled,
            @Nullable DurableCallLedgerService ledger) {
        this(db, tx, mapper, leases, bridge, policies, search, draft, dshSource, mode, scenario, scriptedEnabled,
                deadlineSeconds, charBudget, topHits, neighbours, queueAdmission, quotaGuard, hybridRetrieval,
                hybridRetrievalEnabled, ledger, new SentenceClaimAuditService(new EvidenceVerificationService(
                        mapper, System.getenv().getOrDefault("PF_CONTRACTS_DIR", "../../packages/contracts"))));
    }
    VideoQaService(JdbcTemplate db,TransactionTemplate tx,ObjectMapper mapper,JobLease leases,AgentService bridge,PolicySnapshots policies,
            VideoSearchService search,VideoQaDraft draft,String dshSource,String mode,String scenario,boolean scriptedEnabled,
            int deadlineSeconds,int charBudget,int topHits,int neighbours,
            @Nullable QueueAdmissionService queueAdmission,@Nullable QuotaGuardService quotaGuard) {
        this(db,tx,mapper,leases,bridge,policies,search,draft,dshSource,mode,scenario,scriptedEnabled,deadlineSeconds,charBudget,topHits,neighbours,queueAdmission,quotaGuard,null,false,null);
    }
    VideoQaService(JdbcTemplate db,TransactionTemplate tx,ObjectMapper mapper,JobLease leases,AgentService bridge,PolicySnapshots policies,
            VideoSearchService search,VideoQaDraft draft,String dshSource,String mode,String scenario,boolean scriptedEnabled,
            int deadlineSeconds,int charBudget,int topHits,int neighbours) {
        this(db,tx,mapper,leases,bridge,policies,search,draft,dshSource,mode,scenario,scriptedEnabled,deadlineSeconds,charBudget,topHits,neighbours,null,null,null,false,null);
    }
    /** Startup check for the window settings; a bad value refuses the context instead of serving an odd window. */
    static void requireWindow(int topHits,int neighbours) {
        if(topHits<1||topHits>MAX_TOP_HITS)throw new IllegalArgumentException("pf.video-qa.top-hits must be between 1 and "+MAX_TOP_HITS);
        if(neighbours<0||neighbours>MAX_NEIGHBOURS)throw new IllegalArgumentException("pf.video-qa.neighbours must be between 0 and "+MAX_NEIGHBOURS);
    }
    /** Tests and tools without a Spring context: the draft contract is read from PF_CONTRACTS_DIR. */
    VideoQaService(JdbcTemplate db,TransactionTemplate tx,ObjectMapper mapper,JobLease leases,AgentService bridge,PolicySnapshots policies,
            VideoSearchService search,String dshSource,String mode,String scenario,boolean scriptedEnabled,int deadlineSeconds,int charBudget) {
        this(db,tx,mapper,leases,bridge,policies,search,dshSource,mode,scenario,scriptedEnabled,deadlineSeconds,charBudget,DEFAULT_TOP_HITS,DEFAULT_NEIGHBOURS);
    }
    /** As above, with the window settings spelled out (Q20). */
    VideoQaService(JdbcTemplate db,TransactionTemplate tx,ObjectMapper mapper,JobLease leases,AgentService bridge,PolicySnapshots policies,
            VideoSearchService search,String dshSource,String mode,String scenario,boolean scriptedEnabled,int deadlineSeconds,int charBudget,
            int topHits,int neighbours) {
        this(db,tx,mapper,leases,bridge,policies,search,new VideoQaDraft(mapper,System.getenv().getOrDefault("PF_CONTRACTS_DIR","../../packages/contracts")),
                dshSource,mode,scenario,scriptedEnabled,deadlineSeconds,charBudget,topHits,neighbours);
    }

    /** The attempt reads and is published in this JVM, so the bridge loops back to this process's port. */
    @EventListener
    void onWebServerReady(WebServerInitializedEvent event){localPort=event.getWebServer().getPort();}
    private String bridgeUrl() {
        if(localPort<=0)throw new IllegalStateException("PF-VIDEO-QA-BRIDGE-PORT 视频问答需要本进程 HTTP 端口来承载内部桥");
        return "http://127.0.0.1:"+localPort;
    }
    /** Test-only: the scripted model records the assembled request there (Q7). Never set in production. */
    void capturePromptTo(Path file){promptCapture=file;}

    private static String sha(String text) {
        try {return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8)));}
        catch(Exception error){throw new IllegalStateException(error);}
    }
    private static boolean yes(Object value){return Boolean.TRUE.equals(value)||value instanceof Number number&&number.intValue()==1;}
    private static long number(Object value){return ((Number)value).longValue();}

    // ---------------------------------------------------------------- admission

    Map<String,Object> accept(long user,String videoId,long sourceVersion,String question,String threadId,String idem) {
        return accept(user,videoId,sourceVersion,question,threadId,idem,null);
    }

    Map<String,Object> accept(long user,String videoId,long sourceVersion,String question,String threadId,String idem,
                              @Nullable VideoQaFocus focus) {
        // A follow-up inherits the thread's scope. A different interval requires a new question.
        if(threadId!=null && focus!=null)throw ApiError.bad("SOURCE_RANGE_INVALID");
        if(idem==null||!idem.matches("[A-Za-z0-9_-]{8,100}"))throw ApiError.bad("invalid idempotency key");
        String text=question==null?"":question.strip();
        if(text.isEmpty()||text.codePointCount(0,text.length())>MAX_QUESTION_CHARS)throw ApiError.bad("question must be 1 to "+MAX_QUESTION_CHARS+" characters");
        if(threadId!=null&&!threadId.matches("[0-9a-f-]{36}"))throw ApiError.missing();
        if(dshSource.isBlank()||(!scriptedEnabled&&!policies.liveMode(mode)))throw new ApiError(HttpStatus.SERVICE_UNAVAILABLE,"QA_MODEL_UNCONFIGURED");
        QuotaGuardService.Reservation reservation=quotaGuard==null?null:quotaGuard.reserve(user,"video_qa");
        boolean createdNew=false;
        boolean[] inserted=new boolean[1];
        try {
            Map<String,Object> response=tx.execute(state->{
                if(queueAdmission!=null)queueAdmission.lockLane(OPERATION);
                // Lock order: this user's row (serialises one user's admissions for QA_BUSY), the video row
                // shared, then the thread row. No statistics row is touched (S3-03 R3).
                db.queryForList("SELECT id FROM pf_user WHERE id=? FOR UPDATE",user);
                var videos=db.queryForList("SELECT status,source_version,evidence_revision,content_sha256,duration_ms FROM pf_public_video WHERE id=? FOR SHARE",videoId);
                if(videos.size()!=1||!"PUBLISHED".equals(videos.getFirst().get("status")))throw ApiError.missing();
                if(number(videos.getFirst().get("source_version"))!=sourceVersion)throw ApiError.conflict("video source version changed");
                long evidenceRevision=number(videos.getFirst().get("evidence_revision"));
                if(focus!=null && focus.endMs()>number(videos.getFirst().get("duration_ms"))) {
                    throw ApiError.bad("SOURCE_RANGE_INVALID");
                }
                String suffix=focus==null?"":"|focus:"+focus.startMs()+"-"+focus.endMs();
                String digest=sha(videos.getFirst().get("content_sha256")+"|"+sourceVersion+"|"+text+"|"+(threadId==null?"":threadId)+"|"+RULE+"|"+TOOL+"|"+evidenceRevision+suffix);
                var prior=db.queryForList("SELECT j.id,j.request_digest,t.id AS turn_id,t.thread_id,t.turn_no FROM pf_job j JOIN pf_video_qa_turn t ON t.job_id=j.id "
                        +"WHERE j.owner_id=? AND j.operation='VIDEO_QA' AND j.media_id=? AND j.media_version=? AND j.idempotency_key=?",user,videoId,sourceVersion,idem);
                if(!prior.isEmpty()) {
                    if(!digest.equals(prior.getFirst().get("request_digest")))throw ApiError.conflict("idempotency key changed input");
                    var row=prior.getFirst();
                    return admitted((String)row.get("id"),(String)row.get("thread_id"),(String)row.get("turn_id"),((Number)row.get("turn_no")).intValue(),"existing");
                }
                Integer active=db.queryForObject("SELECT COUNT(*) FROM pf_job WHERE owner_id=? AND operation='VIDEO_QA' AND status IN ('QUEUED','RUNNING')",Integer.class,user);
                if(active!=null&&active>=MAX_ACTIVE)throw new ApiError(HttpStatus.TOO_MANY_REQUESTS,"QA_BUSY");
                String thread=threadId;int turnNo;
                VideoQaFocus scope=focus;
                if(thread==null) {
                    thread=UUID.randomUUID().toString();turnNo=1;
                    db.update("INSERT INTO pf_video_qa_thread(id,owner_id,video_id,source_version,evidence_revision,focus_start_ms,focus_end_ms) "
                            +"VALUES(?,?,?,?,?,?,?)",thread,user,videoId,sourceVersion,evidenceRevision,
                            focus==null?null:focus.startMs(),focus==null?null:focus.endMs());
                } else {
                    var threads=db.queryForList("SELECT owner_id,video_id,source_version,evidence_revision,focus_start_ms,focus_end_ms FROM pf_video_qa_thread WHERE id=? FOR UPDATE",thread);
                    if(threads.size()!=1||number(threads.getFirst().get("owner_id"))!=user||!videoId.equals(threads.getFirst().get("video_id")))throw ApiError.missing();
                    if(number(threads.getFirst().get("source_version"))!=sourceVersion
                            || !Long.valueOf(evidenceRevision).equals(threads.getFirst().get("evidence_revision")))throw ApiError.conflict("THREAD_STALE");
                    var turns=db.queryForList("SELECT j.status FROM pf_video_qa_turn t JOIN pf_job j ON j.id=t.job_id WHERE t.thread_id=?",thread);
                    if(turns.size()>=MAX_TURNS)throw ApiError.conflict("THREAD_FULL");
                    if(turns.stream().anyMatch(row->"QUEUED".equals(row.get("status"))||"RUNNING".equals(row.get("status"))))throw ApiError.conflict("TURN_IN_PROGRESS");
                    scope=VideoQaFocus.stored(threads.getFirst());
                    turnNo=turns.size()+1;
                }
                requireEvidence(videoId,sourceVersion,scope);
                if(queueAdmission!=null)queueAdmission.admitInCurrentTx(user,OPERATION);
                String job=UUID.randomUUID().toString(),turn=UUID.randomUUID().toString();
                db.update("INSERT INTO pf_job(id,owner_id,media_id,media_version,operation,idempotency_key,request_digest,status,deadline_at,subject_kind) "
                        +"VALUES(?,?,?,?,'VIDEO_QA',?,?,'QUEUED',DATE_ADD(NOW(3),INTERVAL ? SECOND),'PUBLIC_VIDEO')",job,user,videoId,sourceVersion,idem,digest,deadlineSeconds);
                policies.record(job,mode);
                db.update("INSERT INTO pf_video_qa_turn(id,thread_id,turn_no,question,job_id,status) VALUES(?,?,?,?,?,'PENDING')",turn,thread,turnNo,text,job);
                db.update("INSERT INTO pf_outbox(job_id) VALUES(?)",job);
                inserted[0]=true;
                return admitted(job,thread,turn,turnNo,"QUEUED");
            });
            createdNew=inserted[0];
            return response;
        } catch(DuplicateKeyException race) {throw ApiError.conflict("concurrent idempotency request");}
        finally {if(!createdNew&&quotaGuard!=null)quotaGuard.refund(reservation);}
    }
    private void requireEvidence(String videoId,long version,@Nullable VideoQaFocus focus) {
        if (focus == null) {
            var size = db.queryForMap("SELECT COUNT(*) AS n, COALESCE(SUM(segment_bytes), 0) AS bytes FROM "
                    + "(SELECT OCTET_LENGTH(text_content) AS segment_bytes FROM pf_video_segment"
                    + TEXT_UNITS + " LIMIT ?) AS bounded", videoId, version, MAX_COURSE_UNITS + 1);
            requireCourseBudget(number(size.get("n")), number(size.get("bytes")));
            return;
        }
        var ids = db.queryForList("SELECT id FROM pf_video_segment" + TEXT_UNITS + OVERLAP + " LIMIT ?",
                Long.class, videoId, version, focus.endMs(), focus.startMs(), focus.startMs(), VideoQaFocus.MAX_UNITS + 1);
        if(ids.isEmpty())throw ApiError.conflict("QA_NO_TEXT_EVIDENCE");
        if(ids.size()>VideoQaFocus.MAX_UNITS)throw ApiError.conflict("QA_FOCUS_TOO_DENSE");
    }

    static void requireCourseBudget(long units, long bytes) {
        if (units == 0) throw ApiError.conflict("QA_NO_TEXT_EVIDENCE");
        if (units > MAX_COURSE_UNITS || bytes > MAX_COURSE_TEXT_BYTES) {
            throw ApiError.conflict("QA_FOCUS_TOO_DENSE");
        }
    }

    private static Map<String,Object> admitted(String job,String thread,String turn,int turnNo,String status) {
        var out=new LinkedHashMap<String,Object>();
        out.put("job_id",job);out.put("task_id",job);out.put("thread_id",thread);out.put("turn_id",turn);out.put("turn_no",turnNo);out.put("status",status);
        return out;
    }

    // ---------------------------------------------------------------- execution

    void run(String jobId) {
        JobLease.Claim claim=leases.claim(jobId,JobLease.Subject.VIDEO_QA);if(claim==null)return;
        String attempt=UUID.randomUUID().toString(),run=UUID.randomUUID().toString();
        try {
            Input input=input(jobId);
            PolicySnapshots.VideoQaBound policy=policies.videoQa(jobId);
            long remaining=QuestionReviewService.attemptDeadlineMillis(policy.effectiveDeadline(),claim.remaining(),Instant.now());
            long grantMicros=QuestionReviewService.grantLifetimeMicros(remaining);
            byte[] random=new byte[32];new SecureRandom().nextBytes(random);
            String grant=Base64.getUrlEncoder().withoutPadding().encodeToString(random);
            db.update("INSERT INTO pf_agent_grant(attempt_id,job_id,epoch,claim_token,token_sha256,run_id,expires_at) VALUES(?,?,?,?,?,?,LEAST((SELECT deadline_at FROM pf_job WHERE id=?),DATE_ADD(NOW(3),INTERVAL ? MICROSECOND)))",
                    attempt,jobId,claim.epoch(),claim.token(),sha(grant),run,jobId,grantMicros);
            Map<String,Object> spec=new LinkedHashMap<>();spec.put("task_id",jobId);spec.put("run_id",run);spec.put("attempt_id",attempt);
            spec.put("execution_epoch",claim.epoch());spec.put("claim_token",claim.token());spec.put("owner_id",String.valueOf(input.owner()));
            // RunSpec field names come from the shared protocol; for a video question they name the video version.
            spec.put("case_id",input.videoId());spec.put("source_id",input.videoId());spec.put("source_revision",input.version());
            spec.put("source_sha256",input.contentSha());spec.put("speaker_revision",0);spec.put("rule_version",RULE);spec.put("tool_version",TOOL);
            spec.put("deadline_ms",remaining);spec.put("dsh_source",dshSource);spec.put("bridge_url",bridgeUrl());spec.put("grant_token",grant);
            spec.put("home_path",AgentService.ownedHome(attempt).toString());spec.put("mode",mode);spec.put("scenario",scenario);
            spec.put("execution_policy",policy.execution().wire());spec.put("policy_hash",policy.hash());
            if(promptCapture!=null)spec.put("test_prompt_capture_file",promptCapture.toString());
            String expectedProvider=policies.liveMode(mode)?"deepseek-official":"pf-scripted";
            if(!expectedProvider.equals(policy.provider()))throw new IllegalStateException("EXECUTION_POLICY_INVALID");
            attempts.put(attempt,new ReadAttempt(input,policy.execution().maxQueryCalls()));
            Dispatch dispatch=beginDispatch(input,attempt,claim,policy,mapper.writeValueAsString(spec));
            JsonNode outcome;
            boolean settled=false;
            try {
                long dispatchStarted=System.nanoTime();
                outcome=bridge.invoke(mapper.valueToTree(spec),claim,()->leases.renew(claim,JobLease.Subject.VIDEO_QA)
                        && (dispatch==null || ledger.renewLease(dispatch.callId(),dispatch.attemptId(),dispatch.fence(),LEDGER_LEASE)));
                int elapsedMs=(int)Math.min(Integer.MAX_VALUE,
                        Math.max(0L,Duration.ofNanos(System.nanoTime()-dispatchStarted).toMillis()));
                settle(dispatch,outcome,elapsedMs);
                settled=true;
            } catch (Exception error) {
                if(!settled) {
                    String mapped=failureCode(error.getMessage());
                    markUnknown(dispatch,"QA_FAILED".equals(mapped)?error.getClass().getSimpleName():mapped);
                }
                throw error;
            }
            policy.execution().requireDelivery(outcome,policy.hash());
            if(!bridge.validResult(outcome)||!policy.provider().equals(outcome.path("provider").asText())||!policy.model().equals(outcome.path("model").asText())) {
                throw new IllegalStateException("EXECUTION_ENVELOPE_INVALID");
            }
            if(!jobId.equals(outcome.path("task_id").asText())||!run.equals(outcome.path("run_id").asText())||!attempt.equals(outcome.path("attempt_id").asText())||
                    outcome.path("execution_epoch").asLong()!=claim.epoch()||!outcome.path("cleanup").path("tree_stop_confirmed").asBoolean()||
                    !outcome.path("cleanup").path("home_removed").asBoolean()||outcome.path("registered_tools").size()!=1||
                    !policies.toolForOperation(OPERATION).equals(outcome.path("registered_tools").path(0).asText())) {
                throw new IllegalStateException("EXECUTION_ENVELOPE_INVALID video qa bridge outcome rejected");
            }
            publish(claim,input,attempt,outcome.path("draft"),policy.effectiveDeadline());
        } catch(Exception error) {
            String code=failureCode(error.getMessage());
            log.warn("video_qa_failed task_id={} code={} exception_type={}",jobId,code,error.getClass().getSimpleName());
            if (leases.fail(claim,code,JobLease.Subject.VIDEO_QA)) {
                db.update("UPDATE pf_video_qa_turn SET status='FAILED' WHERE job_id=? AND status='PENDING'",jobId);
            }
        } finally {
            attempts.remove(attempt);
            db.update("UPDATE pf_agent_grant SET state='CLOSED' WHERE attempt_id=? AND state IN ('ACTIVE','READY')",attempt);
        }
    }
    @Nullable private Dispatch beginDispatch(Input input,String attempt,JobLease.Claim claim,
            PolicySnapshots.VideoQaBound policy,String request) {
        if(ledger==null) return null;
        ledger.ensureBudget(input.owner(),OPERATION,1_000_000L);
        String call=tx.execute(status->{
            var live=db.queryForList("""
                    SELECT id FROM pf_job WHERE id=? AND epoch=? AND claim_token=? AND status='RUNNING'
                    AND cancel_requested=FALSE AND lease_until>NOW(3) AND deadline_at>NOW(3) FOR UPDATE
                    """,input.jobId(),claim.epoch(),claim.token());
            if(live.isEmpty()) throw new IllegalStateException("video qa claim lost");
            ledger.recoverBeforeRetry(input.jobId(),input.owner(),OPERATION);
            String id=ledger.prepareCall(input.owner(),OPERATION,input.jobId(),attempt,claim.epoch(),1,
                    sha(request),policy.provider(),policy.model());
            if(!ledger.markDispatching(id,attempt,claim.epoch(),LEDGER_LEASE)) {
                ledger.releasePreparedOrFailedBeforeDispatch(id,attempt,claim.epoch(),"DISPATCH_NOT_GRANTED");
                throw new IllegalStateException("dispatch not granted");
            }
            return id;
        });
        if(call==null) throw new IllegalStateException("dispatch not granted");
        return new Dispatch(call,attempt,claim.epoch());
    }
    private void markUnknown(@Nullable Dispatch dispatch,String code) {
        if(dispatch!=null && ledger!=null) {
            boolean marked=ledger.markUnknown(dispatch.callId(),dispatch.attemptId(),dispatch.fence(),code);
            if(!marked) {
                log.debug("video_qa_ledger_mark_unknown_skipped call_id={} attempt_id={} fence={} code={}",
                        dispatch.callId(),dispatch.attemptId(),dispatch.fence(),code);
            }
        }
    }
    private void settle(@Nullable Dispatch dispatch,@Nullable JsonNode outcome,int elapsedMs) {
        if(dispatch==null || ledger==null) return;
        JsonNode usage=outcome==null?null:outcome.path("usage");
        JsonNode metrics=outcome==null?null:outcome.path("runtime_metrics");
        Long inTok=usage!=null&&usage.path("input").canConvertToLong()?usage.path("input").asLong():null;
        Long outTok=usage!=null&&usage.path("output").canConvertToLong()?usage.path("output").asLong():null;
        Long totalTok=usage!=null&&usage.path("total").canConvertToLong()?usage.path("total").asLong():null;
        String usageStatus=(inTok!=null&&outTok!=null&&totalTok!=null)?"REPORTED":"UNKNOWN";
        String responseModel=outcome!=null&&outcome.path("response_model").isTextual()
                &&!outcome.path("response_model").asText().isBlank()
                ?outcome.path("response_model").asText()
                :(outcome!=null&&outcome.path("model").isTextual()&&!outcome.path("model").asText().isBlank()
                        ?outcome.path("model").asText():mode);
        Integer ttftMs=metrics!=null&&metrics.path("ttft_ms").canConvertToInt()?metrics.path("ttft_ms").asInt():null;
        Integer durationMs=metrics!=null&&metrics.path("total_ms").canConvertToInt()?metrics.path("total_ms").asInt():elapsedMs;
        boolean staged=ledger.stageResult(dispatch.callId(),dispatch.attemptId(),dispatch.fence(),
                usageStatus,inTok,outTok,totalTok,responseModel,ttftMs,durationMs);
        if(!staged) {
            log.warn("video_qa_ledger_stage_rejected call_id={} attempt_id={} fence={}",
                    dispatch.callId(),dispatch.attemptId(),dispatch.fence());
            throw new IllegalStateException("video qa call lease lost");
        }
        boolean committed=ledger.commitCall(dispatch.callId(),dispatch.attemptId(),dispatch.fence(),1L);
        if(!committed) {
            log.warn("video_qa_ledger_commit_rejected call_id={} attempt_id={} fence={}",
                    dispatch.callId(),dispatch.attemptId(),dispatch.fence());
            throw new IllegalStateException("video qa call commit rejected");
        }
    }
    static String failureCode(String message) {
        if(message==null)return "QA_FAILED";
        for(String code:CODES){if(message.contains(code))return code;}
        return "QA_FAILED";
    }
    private Input input(String jobId) {
        var rows=db.queryForList("SELECT j.owner_id,j.media_id,j.media_version,h.evidence_revision,v.evidence_revision AS current_revision,v.content_sha256,t.thread_id,t.turn_no,t.question"+FOCUS_FIELDS+" FROM pf_job j "
                +"JOIN pf_public_video v ON v.id=j.media_id JOIN pf_video_qa_turn t ON t.job_id=j.id "
                +"JOIN pf_video_qa_thread h ON h.id=t.thread_id AND h.owner_id=j.owner_id AND h.video_id=v.id "
                +"WHERE v.status='PUBLISHED' AND h.source_version=v.source_version AND v.source_version=j.media_version AND j.id=? AND j.operation='VIDEO_QA'",jobId);
        if(rows.size()!=1)throw new IllegalStateException("video qa input missing");
        var row=rows.getFirst();
        if(row.get("evidence_revision")==null||number(row.get("evidence_revision"))!=number(row.get("current_revision"))) {
            throw new IllegalStateException("VIDEO_VERSION_CHANGED");
        }
        return new Input(jobId,number(row.get("owner_id")),(String)row.get("media_id"),number(row.get("media_version")),number(row.get("evidence_revision")),(String)row.get("content_sha256"),
                (String)row.get("thread_id"),((Number)row.get("turn_no")).intValue(),(String)row.get("question"),VideoQaFocus.stored(row));
    }

    private void publish(JobLease.Claim claim,Input input,String attempt,JsonNode modelDraft,Instant effectiveDeadline) {
        ReadAttempt readAttempt = attempts.get(attempt);
        Set<String> served = Set.copyOf(readAttempt.served);
        Set<String> citable = Set.copyOf(readAttempt.citable);
        var subject = VideoQaVocabulary.subjectRequirement(input.question());
        boolean checkSubject = !VideoQaRanker.overview(input.question()) && subject.required();
        Set<String> continuations = checkSubject ? readAttempt.continuations(subject, citable) : Set.of();
        String[] status=new String[1];int[] counts=new int[3];
        Boolean saved=tx.execute(state->{
            // Lock order: video row (shared), turn row, job row. Never the statistics row (S3-03 R3).
            var video=db.queryForList("SELECT status,source_version,evidence_revision FROM pf_public_video WHERE id=? FOR SHARE",input.videoId());
            if(video.size()!=1||!"PUBLISHED".equals(video.getFirst().get("status"))||number(video.getFirst().get("source_version"))!=input.version()
                    ||number(video.getFirst().get("evidence_revision"))!=input.evidenceRevision()) {
                throw new IllegalStateException("VIDEO_VERSION_CHANGED");
            }
            var turn=db.queryForList("SELECT status FROM pf_video_qa_turn WHERE job_id=? FOR UPDATE",claim.taskId());
            if(turn.size()!=1||!"PENDING".equals(turn.getFirst().get("status")))return false;
            var jobs=db.queryForList("SELECT j.status,j.epoch,j.claim_token,j.lease_until>NOW(3) AS live,j.deadline_at>NOW(3) AS deadline_live,j.cancel_requested,g.state,g.expires_at>NOW(3) AS grant_live "
                    +"FROM pf_job j JOIN pf_agent_grant g ON g.job_id=j.id AND g.attempt_id=? WHERE j.id=? FOR UPDATE",attempt,claim.taskId());
            if(jobs.size()!=1)return false;var j=jobs.getFirst();
            if(!"RUNNING".equals(j.get("status"))||number(j.get("epoch"))!=claim.epoch()||!claim.token().equals(j.get("claim_token"))||
                    !yes(j.get("live"))||!yes(j.get("deadline_live"))||yes(j.get("cancel_requested"))||!"READY".equals(j.get("state"))||!yes(j.get("grant_live")))return false;
            if(PolicySnapshots.remainingMillis(effectiveDeadline,Instant.now())<=0)throw new IllegalStateException("EXECUTION_DEADLINE");
            VideoQaDraft.Gated gated = gateDraft(db, draft, modelDraft, input.videoId(), input.version(), input.focus(), served);
            ObjectNode answer=mapper.createObjectNode();
            ArrayNode supported = mapper.createArrayNode();
            for (JsonNode sentence : gated.sentences()) {
                if (citationsEligible(sentence, citable) && consistent(sentenceAudit, sentence)
                        && (!checkSubject || subject.test(citedText(sentence)) || quotedContinuation(sentence, continuations))) {
                    supported.add(sentence);
                }
            }
            counts[2] = gated.sentences().size() - supported.size();
            answer.put("status", supported.isEmpty() ? "NO_EVIDENCE" : "ANSWERED");
            answer.set("sentences", supported);
            answer.put("unsupported_sentence_dropped", counts[2]);
            answer.put("uncited_sentence_dropped",gated.dropped());
            answer.put("video_id",input.videoId());answer.put("source_version",input.version());answer.put("thread_id",input.threadId());
            answer.put("evidence_revision",input.evidenceRevision());
            answer.put("turn_no",input.turnNo());answer.put("rule_version",RULE);answer.put("tool_version",TOOL);
            ArrayNode servedUnits=answer.putArray("served_units");
            for(String id:new TreeSet<>(served))servedUnits.add(id);
            String json;try{json=mapper.writeValueAsString(answer);}catch(Exception error){throw new IllegalStateException(error);}
            db.update("UPDATE pf_video_qa_turn SET status=?,answer_json=? WHERE job_id=? AND status='PENDING'",answer.path("status").asText(),json,claim.taskId());
            if(db.update("UPDATE pf_job SET status='SUCCEEDED',result_json=?,claim_token=NULL,lease_until=NULL,updated_at=NOW(3) WHERE id=? AND status='RUNNING' AND claim_token=?",
                    json,claim.taskId(),claim.token())!=1)throw new IllegalStateException("video qa terminal update failed");
            db.update("UPDATE pf_agent_grant SET state='CLOSED' WHERE attempt_id=?",attempt);
            status[0]=answer.path("status").asText();counts[0]=supported.size();counts[1]=gated.dropped();
            return true;
        });
        if(!Boolean.TRUE.equals(saved))throw new IllegalStateException("video qa publication qualification lost");
        log.info("video_qa_published task_id={} status={} sentences={} uncited_sentence_dropped={} unsupported_sentence_dropped={} served={}",claim.taskId(),status[0],counts[0],counts[1],counts[2],served.size());
    }
    /**
     * Check each surviving claim against its own database citations, never the whole window.
     * Inline strings cannot rebind references. Low lexical overlap alone is inconclusive for
     * cross-language answers, but contradictions and unsupported quantities/entities are blocked.
     */
    private static boolean citationsEligible(JsonNode sentence, Set<String> citable) {
        for (JsonNode citation : sentence.path("citations")) {
            if (!citable.contains(citation.path("unit_id").asText())) return false;
        }
        return true;
    }

    // The previous cue identifies the pronoun only. It cannot support a paraphrase, number or
    // any other assertion. The only eligible claim here is the exact quote of the actual hit.
    private static boolean quotedContinuation(JsonNode sentence, Set<String> continuations) {
        JsonNode citations = sentence.path("citations");
        return citations.size() == 1 && continuations.contains(citations.get(0).path("unit_id").asText())
                && sentence.path("text").asText().equals(citations.get(0).path("text").asText().strip());
    }

    private static String citedText(JsonNode sentence) {
        var quoted = new StringBuilder();
        for (JsonNode citation : sentence.path("citations")) {
            quoted.append(citation.path("text").asText()).append('\n');
        }
        return VideoSearchService.normalize(quoted.toString());
    }

    static boolean consistent(SentenceClaimAuditService audit, JsonNode sentence) {
        List<CitedSegment> sources = new ArrayList<>();
        for (JsonNode citation : sentence.path("citations")) {
            sources.add(new CitedSegment(citation.path("unit_id").asText(), citation.path("origin").asText(),
                    citation.path("text").asText(), citation.path("start_ms").asLong(), citation.path("end_ms").asLong()));
        }
        return VideoQaGrounding.consistent(audit, sentence.path("text").asText(), sources);
    }

    /** Citations are resolved against stored rows only; the model's text never decides what a unit is. */
    static VideoQaDraft.Gated gateDraft(JdbcTemplate db, VideoQaDraft draft, JsonNode modelDraft,
            String videoId, long version, @Nullable VideoQaFocus focus, Set<String> served) {
        Map<String, String> precision = new LinkedHashMap<>();
        var resolver = resolveReferences(db, focus, served, modelDraft, precision);
        var gated = draft.gate(modelDraft, videoId, version, served, resolver);
        for (JsonNode sentence : gated.sentences()) {
            for (JsonNode citation : sentence.path("citations")) {
                String unitId = citation.path("unit_id").asText();
                ((ObjectNode) citation).put("time_precision", precision.get(unitId));
            }
        }
        return gated;
    }

    static VideoQaDraft.Resolver resolveReferences(JdbcTemplate db, @Nullable VideoQaFocus focus,
            Set<String> served, JsonNode modelDraft) {
        return resolveReferences(db, focus, served, modelDraft, new LinkedHashMap<>());
    }

    private static VideoQaDraft.Resolver resolveReferences(JdbcTemplate db, @Nullable VideoQaFocus focus,
            Set<String> served, JsonNode modelDraft, Map<String, String> precision) {
        Set<Long> unitIds = new java.util.LinkedHashSet<>();
        Set<Long> danmuIds = new java.util.LinkedHashSet<>();
        modelDraft.path("sentences").forEach(sentence -> sentence.path("cites").forEach(cite -> {
            String value = cite.asText();
            VideoQaDraft.segmentId(value).ifPresent(unitIds::add);
            VideoQaDraft.danmuId(value).ifPresent(danmuIds::add);
        }));
        Map<Long,Map<String,Object>> unitRows = new LinkedHashMap<>();
        if (!unitIds.isEmpty()) {
            String marks = String.join(",", java.util.Collections.nCopies(unitIds.size(), "?"));
            List<Object> args = new ArrayList<>(unitIds);
            for (Map<String,Object> row : db.queryForList("SELECT id,video_id,source_version,source_type,start_ms,end_ms,origin,time_precision,text_content FROM pf_video_segment WHERE id IN (" + marks + ")", args.toArray())) {
                unitRows.put(((Number) row.get("id")).longValue(), row);
            }
            if (!unitRows.keySet().containsAll(unitIds)) throw new VideoQaDraft.ForeignCitation("missing_unit");
        }
        Set<Long> existingDanmu = new java.util.HashSet<>();
        if (!danmuIds.isEmpty()) {
            String marks = String.join(",", java.util.Collections.nCopies(danmuIds.size(), "?"));
            for (Map<String,Object> row : db.queryForList("SELECT id FROM pf_video_danmu WHERE id IN (" + marks + ")", danmuIds.toArray())) {
                existingDanmu.add(((Number) row.get("id")).longValue());
            }
            if (!existingDanmu.containsAll(danmuIds)) throw new VideoQaDraft.ForeignCitation("missing_danmu");
        }
        return new VideoQaDraft.Resolver() {
            // Both draft gates resolve references in the same transaction. Keep foreign units
            // visible to the rejection gate, even when their timestamp lies outside the focus.
            private final Map<String,Optional<VideoQaDraft.Unit>> resolved=new LinkedHashMap<>();
            @Override public Optional<VideoQaDraft.Unit> unit(String unitId) {
                return resolved.computeIfAbsent(unitId,this::lookup);
            }
            private Optional<VideoQaDraft.Unit> lookup(String unitId) {
                Optional<Long> id=VideoQaDraft.segmentId(unitId);
                if(id.isEmpty())return Optional.empty();
                var row=unitRows.get(id.get());
                if(row==null)return Optional.empty();
                if(focus!=null && served.contains(unitId) && !focus.overlaps((String)row.get("source_type"),number(row.get("start_ms")),number(row.get("end_ms")))) {
                    throw new IllegalStateException("VIDEO_VERSION_CHANGED");
                }
                String origin = VideoSegmentOrigin.wire((String) row.get("origin"));
                precision.put(unitId, VideoSegmentOrigin.resolveTimePrecision(origin, (String) row.get("time_precision")));
                return Optional.of(new VideoQaDraft.Unit(unitId,(String)row.get("video_id"),number(row.get("source_version")),(String)row.get("source_type"),
                        number(row.get("start_ms")),number(row.get("end_ms")),origin,(String)row.get("text_content")));
            }
            @Override public boolean danmu(long danmuId) {
                return existingDanmu.contains(danmuId);
            }
        };
    }

    // ---------------------------------------------------------------- the tool (internal bridge)

    /** The grant, the job and a PUBLISHED video at the job's version, in one statement; anything else is a 404. */
    private ReadAttempt requireGrant(String attempt,String token,String videoId,String ownerId) {
        if(token==null||token.length()<40)throw ApiError.unauthorized();
        QuestionReviewService.requireActiveGrant(db.queryForList("SELECT state,TIMESTAMPDIFF(MICROSECOND,expires_at,NOW(3)) AS expired_micros FROM pf_agent_grant WHERE attempt_id=? AND token_sha256=?",attempt,sha(token)));
        var rows=db.queryForList("SELECT j.id,j.owner_id,j.media_id,j.media_version,v.evidence_revision"+FOCUS_FIELDS+" FROM pf_agent_grant g JOIN pf_job j ON j.id=g.job_id "
                +"JOIN pf_video_qa_turn t ON t.job_id=j.id JOIN pf_public_video v ON v.id=j.media_id "
                +"JOIN pf_video_qa_thread h ON h.id=t.thread_id AND h.owner_id=j.owner_id AND h.video_id=v.id "
                +"AND h.source_version=v.source_version AND h.evidence_revision=v.evidence_revision WHERE g.attempt_id=? AND g.token_sha256=? AND g.state='ACTIVE' "
                +"AND g.expires_at>NOW(3) AND j.operation='VIDEO_QA' AND j.subject_kind='PUBLIC_VIDEO' AND j.epoch=g.epoch AND j.claim_token=g.claim_token "
                +"AND j.status='RUNNING' AND j.lease_until>NOW(3) AND j.deadline_at>NOW(3) AND j.cancel_requested=FALSE AND v.status='PUBLISHED' AND v.source_version=j.media_version",
                attempt,sha(token));
        if(rows.size()!=1) {
            log.warn("video_qa_grant_preconditions_mismatch attempt_id={} code=RESOURCE_NOT_FOUND",attempt);
            throw ApiError.missing();
        }
        var row=rows.getFirst();
        if(!String.valueOf(row.get("owner_id")).equals(ownerId)||!videoId.equals(row.get("media_id")))throw ApiError.missing();
        ReadAttempt state=attempts.get(attempt);
        if(state==null || !state.input.jobId().equals(row.get("id"))
                || state.input.owner()!=number(row.get("owner_id"))
                || !state.input.videoId().equals(row.get("media_id"))
                || state.input.version()!=number(row.get("media_version"))
                || state.input.evidenceRevision()!=number(row.get("evidence_revision"))
                || !Objects.equals(state.input.focus(),VideoQaFocus.stored(row)))throw ApiError.missing();
        return state;
    }

    private record Pages(Window window, List<String> starts, boolean contextOnly) {}
    private record Read(Pages pages,int limit,int remainingQueries) {}

    /** The execution policy and source are fixed by the worker. A cache hit still consumes a call. */
    private final class ReadAttempt {
        private final Input input;
        private final int maxQueries;
        private final Set<String> served=ConcurrentHashMap.newKeySet();
        private final Set<String> citable = ConcurrentHashMap.newKeySet();
        private final Map<String,Pages> windows=new LinkedHashMap<>();
        private List<Map<String,Object>> evidence;
        private int calls,queries,toolCallLimit;

        private ReadAttempt(Input input,int maxQueries) {
            this.input=input;
            this.maxQueries=maxQueries;
        }

        synchronized Read read(@Nullable String words) {
            // Initialise once. Clamp even a failed first read so repeated failures cannot trigger
            // an unlimited number of rankings. No cache or retry can refill either counter.
            if(++calls>(toolCallLimit==0?3:toolCallLimit)) {
                throw new ApiError(HttpStatus.TOO_MANY_REQUESTS,"TOOL_CALL_LIMIT call "+calls+" over "+toolCallLimit);
            }
            if(words!=null && ++queries>maxQueries) {
                log.info("video_qa_query_budget_exceeded task_id={} queries={} limit={}",input.jobId(),queries,maxQueries);
                throw ApiError.conflict("QUERY_BUDGET_EXCEEDED at most "+maxQueries+" query calls per attempt");
            }
            Pages initial=windows.computeIfAbsent(null,this::load);
            toolCallLimit=Math.min(8,Math.max(3,initial.starts().size()+2));
            Pages requested=words==null?initial:windows.computeIfAbsent(words,this::load);
            return new Read(requested,toolCallLimit,Math.max(0,maxQueries-queries));
        }

        /** Adjacency is checked on the full authorized snapshot, never on a collapsed top-k list. */
        synchronized Set<String> continuations(SubjectRequirement subject, Set<String> eligible) {
            Pages initial = windows.get(null);
            if (initial == null || initial.window().hits().isEmpty()) return Set.of();
            var hits = Set.copyOf(initial.window().hits());
            var allowed = new TreeSet<String>();
            for (int i = 1; i < evidence.size(); i++) {
                var current = evidence.get(i);
                String id = (String) current.get("id");
                if (!hits.contains(id) || !eligible.contains(id)) continue;
                var previous = evidence.get(i - 1);
                if (!eligible.contains(previous.get("id")) || !"NARRATION".equals(previous.get("source_type"))
                        || !"NARRATION".equals(current.get("source_type"))
                        || !Objects.equals(previous.get("origin"), current.get("origin"))) {
                    continue;
                }
                long gap = number(current.get("start_ms")) - number(previous.get("end_ms"));
                if (gap >= 0 && gap <= 2_000 && subject.continuesSubject(
                        VideoSearchService.normalize((String) previous.get("text")),
                        VideoSearchService.normalize((String) current.get("text")))) {
                    allowed.add(id);
                }
            }
            return Set.copyOf(allowed);
        }

        private Pages load(@Nullable String words) {
            String query=words==null?input.question():words;
            if (evidence == null) evidence = textUnits(db, input.videoId(), input.version(), input.focus());
            Window selected;
            boolean contextOnly = false;
            if (input.focus() != null) {
                selected = VideoQaFocus.window(evidence, query, words == null, topHits, neighbours);
                contextOnly = selected.hits().isEmpty() && !VideoQaRanker.overview(query)
                        && VideoQaRanker.crossScript(query, evidence);
            } else if (words == null && VideoQaRanker.overview(query)) {
                // A summary needs coverage, not false keyword hits on "video" or "course".
                selected = VideoQaFocus.sample(evidence, topHits, neighbours);
            } else {
                List<Long> ranked = rankSegments(input.owner(), input.videoId(), input.version(), query, evidence);
                if (!ranked.isEmpty()) {
                    selected = window(evidence, ranked, topHits, neighbours);
                } else if (words == null && VideoQaRanker.crossScript(query, evidence)) {
                    // A linguistic sample can guide a rewrite but cannot on its own justify an answer.
                    contextOnly = true;
                    selected = VideoQaFocus.sample(evidence, topHits, neighbours);
                } else {
                    selected = new Window(List.of(), List.of());
                }
            }
            return new Pages(selected, pageStarts(selected.units()), contextOnly);
        }
    }

    JsonNode authorized(String attempt,String token,String videoId,String ownerId,String cursor,String query) {
        ReadAttempt state=requireGrant(attempt,token,videoId,ownerId);
        Input input=state.input;
        String question=input.question(),threadId=input.threadId();
        long version=input.version();
        int turnNo=input.turnNo();
        String words=null;
        if(query!=null) {
            words=query.strip();
            if(words.isEmpty()||words.codePointCount(0,words.length())>MAX_QUERY_CHARS)throw ApiError.bad("QUERY_INVALID query must be 1 to "+MAX_QUERY_CHARS+" characters");
        }
        Read read=state.read(words);
        Window window=read.pages().window();
        TranscriptWindow.Page page;
        try {page=TranscriptWindow.page(window.units(),cursor,charBudget);}
        catch(IllegalArgumentException unknown) {throw ApiError.bad("unknown cursor");}
        List<String> starts=read.pages().starts();
        var units=new ArrayList<Map<String,Object>>();
        for(var unit:page.segments()) {
            var out=new LinkedHashMap<String,Object>();
            out.put("unit_id",unit.get("id"));out.put("start_ms",unit.get("start_ms"));out.put("end_ms",unit.get("end_ms"));
            out.put("source_type",unit.get("source_type"));out.put("origin",unit.get("origin"));
            out.put("time_precision",unit.get("time_precision"));out.put("text",unit.get("text"));
            units.add(out);
        }
        int pageNumber=cursor==null?1:Math.max(1,starts.indexOf(cursor)+1);
        Map<String,Object> reference=new LinkedHashMap<>();
        reference.put("evidence_revision",input.evidenceRevision());
        if(input.focus()!=null) {
            reference.put("focus_start_ms",input.focus().startMs());
            reference.put("focus_end_ms",input.focus().endMs());
        }
        reference.put("query",words);reference.put("hits",window.hits());reference.put("units",units);
        var parts=new ArrayList<Map<String,Object>>();
        parts.add(part("system_prompt","video-qa-v1",Map.of("prompt","prompts/video-qa-v1.txt","protocol",RULE)));
        var history=history(threadId,turnNo);
        if(!history.isEmpty())parts.add(part("memory_context","thread-"+threadId+"-before-"+turnNo,Map.of("previous_turns",history)));
        parts.add(part("reference_context","video-"+videoId+"-v"+version+"-"+(words==null?"question":"query")+"-p"+pageNumber,reference));
        parts.add(part("current_context","turn-"+turnNo,Map.of("question",question)));
        Map<String,Object> envelope=new LinkedHashMap<>();
        envelope.put("schemaVersion","1.0");envelope.put("phase","LOOP");envelope.put("policyVersion",RULE);envelope.put("parts",parts);
        Map<String,Object> content=new LinkedHashMap<>();
        content.put("context_envelope",envelope);
        content.put("page",pageNumber);content.put("pages",Math.max(1,starts.size()));content.put("next_cursor",page.nextCursor());
        content.put("truncated",page.truncated());content.put("char_budget",page.charBudget());
        content.put("returned_units",page.returnedSegments());content.put("total_units",page.totalSegments());
        content.put("tool_call_limit",read.limit());content.put("query_calls_remaining",read.remainingQueries());
        JsonNode result=mapper.valueToTree(content);
        // Any ranking, page hit, or history read may outlive the authorization.
        requireGrant(attempt,token,videoId,ownerId);
        for (var unit : page.segments()) {
            String id = (String) unit.get("id");
            state.served.add(id);
            if (!read.pages().contextOnly()) state.citable.add(id);
        }
        return result;
    }
    private static Map<String,Object> part(String slot,String revision,Object payload) {
        var part=new LinkedHashMap<String,Object>();part.put("slot",slot);part.put("revision",revision);part.put("payload",payload);
        return part;
    }
    void ready(String attempt,String token,String videoId,String ownerId) {
        requireGrant(attempt,token,videoId,ownerId);
        if(db.update("UPDATE pf_agent_grant SET state='READY' WHERE attempt_id=? AND token_sha256=? AND state='ACTIVE'",attempt,sha(token))!=1) {
            throw ApiError.conflict("ATTEMPT_ALREADY_RETURNED");
        }
    }

    /**
     * S2 optional hybrid RRF recall: when enabled, fuses lexical and vector hits through
     * {@link HybridRetrievalService} while falling back cleanly to lexical ranking on empty or error.
     */
    private List<Long> rankSegments(long ownerId, String videoId, long version, String queryText,
                                    List<Map<String, Object>> evidence) {
        if(!hybridRetrievalEnabled||hybridRetrieval==null) {
            return search.rankedSegmentIds(evidence,queryText);
        }
        try {
            var request=new RetrievalPort.HybridSearchRequest(
                    ownerId,videoId,version,queryText,Math.max(topHits*2,10),false,List.of(),0,null);
            var result=hybridRetrieval.searchHybrid(request);
            List<Long> ids=new ArrayList<>();
            for(var hit:result.videoHits()) {
                Long parsed=parseSegmentId(hit.documentId());
                if(parsed!=null&&!ids.contains(parsed))ids.add(parsed);
            }
            if(!ids.isEmpty())return ids;
        } catch(RuntimeException hybridFailure) {
            log.warn("video_qa_hybrid_retrieval_fallback video_id={} type={}",videoId,hybridFailure.getClass().getSimpleName());
        }
        return search.rankedSegmentIds(evidence,queryText);
    }
    private static Long parseSegmentId(String rawId) {
        if(rawId==null||rawId.isBlank())return null;
        String clean=rawId.trim();
        if(clean.startsWith("u")||clean.startsWith("U"))clean=clean.substring(1);
        try {long id=Long.parseLong(clean);return id>0?id:null;}
        catch(NumberFormatException ignored) {return null;}
    }

    /** Narration and OCR units of one version in time order, shaped for {@link TranscriptWindow}. */
    static List<Map<String,Object>> textUnits(JdbcTemplate db,String videoId,long version,@Nullable VideoQaFocus focus) {
        var args=new ArrayList<Object>(List.of(videoId,version));
        if(focus!=null)args.addAll(List.of(focus.endMs(),focus.startMs(),focus.startMs()));
        String sql="SELECT id,start_ms,end_ms,source_type,origin,time_precision,text_content FROM pf_video_segment FORCE INDEX (idx_video_segment_source) "
                +TEXT_UNITS+(focus==null?"":OVERLAP)+" ORDER BY start_ms,id"
                +" LIMIT "+((focus==null ? MAX_COURSE_UNITS : VideoQaFocus.MAX_UNITS) + 1);
        List<Map<String,Object>> rows=db.query(sql,(rs,n)->{
            Map<String,Object> unit=new LinkedHashMap<>();
            unit.put("id",VideoQaDraft.unitId(rs.getLong("id")));unit.put("start_ms",rs.getLong("start_ms"));unit.put("end_ms",rs.getLong("end_ms"));
            unit.put("source_type",rs.getString("source_type"));
            String orig = rs.getString("origin");
            unit.put("origin",VideoSegmentOrigin.wire(orig));
            unit.put("time_precision",VideoSegmentOrigin.resolveTimePrecision(orig,rs.getString("time_precision")));
            unit.put("text",rs.getString("text_content"));
            return unit;
        },args.toArray());
        if(focus!=null && rows.size()>VideoQaFocus.MAX_UNITS)throw ApiError.conflict("QA_FOCUS_TOO_DENSE");
        // An old queued job might predate the admission check.
        if (focus == null) {
            long bytes = 0;
            for (var row : rows) {
                bytes += ((String) row.get("text")).getBytes(StandardCharsets.UTF_8).length;
                if (bytes > MAX_COURSE_TEXT_BYTES) throw new IllegalStateException("TOOL_EVIDENCE_TOO_LARGE");
            }
            if (rows.size() > MAX_COURSE_UNITS) throw new IllegalStateException("TOOL_EVIDENCE_TOO_LARGE");
        }
        return rows;
    }
    /**
     * The first {@code topHits} ranked ids that are eligible text of this version (repeats skipped), each widened by
     * {@code neighbours} text units on both sides, merged, in time order. Pure: the ranking comes from
     * {@link VideoSearchService#rankedSegmentIds}, so the window can be checked without a database.
     */
    static Window window(List<Map<String,Object>> textUnits,List<Long> ranked,int topHits,int neighbours) {
        Map<String,Integer> position=new LinkedHashMap<>();
        for(int index=0;index<textUnits.size();index++)position.put((String)textUnits.get(index).get("id"),index);
        var hits=new ArrayList<String>();
        for(long id:ranked) {
            String unitId=VideoQaDraft.unitId(id);
            if(position.containsKey(unitId)&&!hits.contains(unitId))hits.add(unitId);
            if(hits.size()==topHits)break;
        }
        var chosen=new TreeSet<Integer>();
        for(String hit:hits) {
            int at=position.get(hit);
            for(int index=Math.max(0,at-neighbours);index<=Math.min(textUnits.size()-1,at+neighbours);index++)chosen.add(index);
        }
        var units=new ArrayList<Map<String,Object>>();
        for(int index:chosen)units.add(textUnits.get(index));
        return new Window(units,hits);
    }
    /** First unit id of every page, so a cursor maps to its page number and the page count is exact. */
    private List<String> pageStarts(List<Map<String,Object>> units) {
        var starts=new ArrayList<String>();
        if(units.isEmpty())return starts;
        String cursor=null;
        do {
            var page=TranscriptWindow.page(units,cursor,charBudget);
            starts.add((String)page.segments().getFirst().get("id"));
            cursor=page.nextCursor();
        } while(cursor!=null);
        return starts;
    }
    /** Earlier turns: the question, and only the sentences that passed the gates, with their citation ids. */
    private List<Map<String,Object>> history(String threadId,int turnNo) {
        var out=new ArrayList<Map<String,Object>>();
        for(var row:db.queryForList("SELECT turn_no,question,status,answer_json FROM pf_video_qa_turn WHERE thread_id=? AND turn_no<? ORDER BY turn_no",threadId,turnNo)) {
            var turn=new LinkedHashMap<String,Object>();
            turn.put("turn_no",row.get("turn_no"));turn.put("question",row.get("question"));
            var sentences=new ArrayList<Map<String,Object>>();
            if("ANSWERED".equals(row.get("status"))&&row.get("answer_json")!=null) {
                JsonNode answer;try{answer=mapper.readTree((String)row.get("answer_json"));}catch(Exception error){throw new IllegalStateException(error);}
                for(JsonNode sentence:answer.path("sentences")) {
                    var cites=new ArrayList<String>();
                    for(JsonNode citation:sentence.path("citations"))cites.add(citation.path("unit_id").asText());
                    sentences.add(Map.of("text",sentence.path("text").asText(),"cites",cites));
                }
            }
            turn.put("answer_status",row.get("status"));turn.put("sentences",sentences);
            out.add(turn);
        }
        return out;
    }

    // ---------------------------------------------------------------- reading and feedback

    Map<String,Object> thread(long user,String videoId,String threadId) {
        var rows=db.queryForList("SELECT h.owner_id,h.video_id,h.source_version,h.evidence_revision,v.evidence_revision AS current_revision,v.status,v.source_version AS current_version"+FOCUS_FIELDS+" FROM pf_video_qa_thread h "
                +"JOIN pf_public_video v ON v.id=h.video_id WHERE h.id=?",threadId);
        if(rows.size()!=1||number(rows.getFirst().get("owner_id"))!=user||!videoId.equals(rows.getFirst().get("video_id"))||
                !"PUBLISHED".equals(rows.getFirst().get("status"))) {throw ApiError.missing();}
        long version=number(rows.getFirst().get("source_version")),current=number(rows.getFirst().get("current_version"));
        var turns=new ArrayList<Map<String,Object>>();
        for(var row:db.queryForList("SELECT t.id,t.turn_no,t.question,t.job_id,t.status,t.answer_json,j.status AS job_status,j.failure_code,f.verdict "
                +"FROM pf_video_qa_turn t JOIN pf_job j ON j.id=t.job_id LEFT JOIN pf_video_qa_feedback f ON f.turn_id=t.id AND f.user_id=? "
                +"WHERE t.thread_id=? ORDER BY t.turn_no",user,threadId)) {
            var turn=new LinkedHashMap<String,Object>();
            turn.put("turn_id",row.get("id"));turn.put("turn_no",row.get("turn_no"));turn.put("question",row.get("question"));turn.put("job_id",row.get("job_id"));
            String status=(String)row.get("status");
            if("PENDING".equals(status)&&!"QUEUED".equals(row.get("job_status"))&&!"RUNNING".equals(row.get("job_status")))status="FAILED";
            turn.put("status",status);
            if("FAILED".equals(status))turn.put("failure_code",row.get("failure_code"));
            if(row.get("answer_json")!=null) {
                try {
                    ObjectNode answer=(ObjectNode)mapper.readTree((String)row.get("answer_json"));
                    answer.remove("served_units");
                    turn.put("answer",answer);
                } catch(Exception error) {throw new IllegalStateException(error);}
            }
            turn.put("feedback",row.get("verdict"));
            turns.add(turn);
        }
        var out=new LinkedHashMap<String,Object>();
        out.put("thread_id",threadId);out.put("video_id",videoId);out.put("source_version",version);out.put("current_version",current);
        Object revision=rows.getFirst().get("evidence_revision");
        boolean stale=revision==null||!revision.equals(rows.getFirst().get("current_revision"));
        var focus=VideoQaFocus.stored(rows.getFirst());
        if(focus!=null)out.put("focus",focus);
        out.put("evidence_revision",revision);
        out.put("current_evidence_revision",rows.getFirst().get("current_revision"));
        out.put("read_only",current!=version||stale);
        out.put("notice",current!=version?"视频已更新":stale?"视频证据已更新，请重新提问":null);out.put("turns",turns);
        return out;
    }

    /**
     * Q18 (r1.1): one transaction that locks the video row shared before it reads the turn or inserts, the
     * same "video row, then question rows" direction as admission, publication and withdraw. Reading first
     * and inserting straight away let the insert's foreign-key check lock the turn row with no video lock
     * held: against a concurrent withdraw (video row exclusive, then feedback, turns, threads) that ended in
     * a foreign-key failure or a deadlock instead of a 404.
     */
    Map<String,Object> feedback(long user,String videoId,String turnId,String verdict) {
        if(verdict==null||!VERDICTS.contains(verdict))throw ApiError.bad("verdict must be HELPFUL, WRONG_EVIDENCE or NOT_HELPFUL");
        tx.executeWithoutResult(state->{
            var video=db.queryForList("SELECT status,source_version,evidence_revision FROM pf_public_video WHERE id=? FOR SHARE",videoId);
            if(video.size()!=1||!"PUBLISHED".equals(video.getFirst().get("status")))throw ApiError.missing();
            // A locking read: it sees what a withdraw committed while this transaction waited for the video row.
            var rows=db.queryForList("SELECT t.status,h.owner_id,h.video_id,h.source_version,h.evidence_revision FROM pf_video_qa_turn t JOIN pf_video_qa_thread h ON h.id=t.thread_id "
                    +"WHERE t.id=? FOR SHARE",turnId);
            if(rows.size()!=1||number(rows.getFirst().get("owner_id"))!=user||!videoId.equals(rows.getFirst().get("video_id"))) {throw ApiError.missing();}
            if(!video.getFirst().get("source_version").equals(rows.getFirst().get("source_version"))
                    ||!video.getFirst().get("evidence_revision").equals(rows.getFirst().get("evidence_revision"))) {
                throw ApiError.conflict("THREAD_STALE");
            }
            String status=(String)rows.getFirst().get("status");
            if(!"ANSWERED".equals(status)&&!"NO_EVIDENCE".equals(status))throw ApiError.conflict("TURN_NOT_ANSWERED");
            // One row per (turn, user): a repeated PUT updates it. Feedback never touches the answer.
            db.update("INSERT INTO pf_video_qa_feedback(turn_id,user_id,verdict) VALUES(?,?,?) AS fresh ON DUPLICATE KEY UPDATE verdict=fresh.verdict,updated_at=NOW(3)",turnId,user,verdict);
        });
        var out=new LinkedHashMap<String,Object>();out.put("turn_id",turnId);out.put("verdict",verdict);
        return out;
    }
}
