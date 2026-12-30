package dev.pitayaflow.backend;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.pitayaflow.backend.interview.MaterialExcerptService;
import dev.pitayaflow.backend.interview.DraftOutlineService;
import dev.pitayaflow.backend.interview.ReviewIncrementalReuseService;
import dev.pitayaflow.backend.interview.ReviewIncrementalReuseService.ReusePlan;
import dev.pitayaflow.backend.interview.ReviewIncrementalReuseService.Snapshot;
import dev.pitayaflow.backend.resilience.DurableCallLedgerService;
import dev.pitayaflow.backend.resilience.QueueAdmissionService;
import dev.pitayaflow.backend.resilience.QuotaGuardService;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.boot.web.context.WebServerInitializedEvent;
import org.springframework.context.event.EventListener;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

/** Task-bound full transcript review. Every published reference is checked against durable transcript rows. */
@Service
final class QuestionReviewService implements ReviewIncrementalReuseService.Planner {
    private static final Logger log=LoggerFactory.getLogger(QuestionReviewService.class);
    /*
     * PF-PROVENANCE-01 A: the triple moves with the contract it names, one component at a time.
     *
     * RULE — owns publish preconditions; -5 requires execution eligibility and independent provenance.
     * TOOL — owns the shape `read-review-transcript` returns. Bumped to 3 because the response now
     *   always carries `outline` with `groups` (the server refuses to serve a review without one),
     *   and the draft must match that group count; the call's semantics changed, not just its text.
     * MODEL — owns the model/prompt pair; -9 records the provider id moving from the retired
     *   `deepseek-chat` to `deepseek-flash` with no prompt change (PF-MODEL-01); -10 adds the
     *   practice-draft comparison section and the generated `practice_feedback` field list (PF-MR2-05 B).
     * RULE -13 (PF-MR2-05): a material citation that does not match the selected material is dropped
     *   with a reason instead of voiding the draft, and `practice_feedback` is validated per question.
     * RULE -14 / MODEL -11 (PF-MR2-06): outline positions accept 待确认 (outline-roles.json), a 待确认
     *   segment anywhere in a group makes it uncertain with unknown_role_in_group, and the prompt says so.
     * RULE -15 / MODEL -12 (PF-MR2-07): every published reference carries the transcript role
     *   (report_schema 8) and ReviewDraftContract loads pending-role-text.json; the prompt and the
     *   scripted model no longer turn 待确认 words into the user's revised answer.
     */
    static final String RULE="question-review-18", MODEL="pf-scripted-s2-14", TOOL="read-review-transcript-3";
    static final int SAFE_PAGE_BYTES = 200_000;
    private final JdbcTemplate db;private final TransactionTemplate tx;private final ObjectMapper mapper;
    private final JobLease leases;private final AgentService bridge;private final MaterialService materials;private final PracticeService practice;
    private final PolicySnapshots policies;
    // PF-CONSISTENCY-01 A: the same field limits the worker reads; no second copy of the rule here.
    private final ReviewDraftContract contract;
    private final MaterialExcerptService materialExcerpts;
    private final ReviewMaterialWindowAdapter materialWindowAdapter;
    private final ReviewReportViewSupport reportViewSupport;
    @Nullable private final ReviewIncrementalReuseService reuse;
    @Nullable private final DurableCallLedgerService ledger;
    private final Map<String,ReusePlan> attemptPlans = new ConcurrentHashMap<>();
    // PF-STABLE-01 A: the ids this attempt actually received from the paged source, per attempt.
    // Package-private so storage tests can seed the pages an attempt would have received.
    final Map<String,Set<String>> attemptServed=new ConcurrentHashMap<>();
    /**
     * PF-JOURNEY-01: the port this process actually listens on. The review attempt must read its
     * transcript from the same JVM that will publish it, because {@code attemptServed} lives in
     * memory; a split deployment used to read on the api process and publish on the worker, which
     * made every review fail with SERVED_SET_LOST.
     *
     * <p>PF-PRACTICE-01 closes PF-REPORT C: both the configured and actual ports must be positive.
     * A random port allocated for configuration 0 does not satisfy that deployment contract.
     */
    private volatile int localPort;
    private volatile int configuredPort;
    private final String dshSource,scenario,reviewMode;private final boolean scriptedEnabled;private final int deadlineSeconds;private final int resultHoldMs;
    @Nullable private final QueueAdmissionService queueAdmission;@Nullable private final QuotaGuardService quotaGuard;
    @Autowired QuestionReviewService(JdbcTemplate db,TransactionTemplate tx,ObjectMapper mapper,JobLease leases,AgentService bridge,MaterialService materials,PracticeService practice,
            @Value("${pf.agent.dsh-source:}") String dshSource,
            @Value("${pf.review.scenario:success}") String scenario,
            @Value("${pf.review.mode:review}") String reviewMode,
            @Value("${pf.review.scripted-enabled:false}") boolean scriptedEnabled,
            @Value("${pf.review.result-hold-ms:0}") int resultHoldMs,
            @Value("${pf.review.deadline-seconds:300}") int deadlineSeconds,PolicySnapshots policies,ReviewDraftContract contract,
            @Nullable QueueAdmissionService queueAdmission,@Nullable QuotaGuardService quotaGuard,
            @Nullable MaterialExcerptService materialExcerpts, @Nullable ReviewIncrementalReuseService reuse,
            @Nullable DurableCallLedgerService ledger) {
        this.reuse = reuse;
        this.ledger = ledger;
        this.db=db;this.tx=tx;this.mapper=mapper;this.leases=leases;this.bridge=bridge;this.materials=materials;this.practice=practice;
        this.contract=contract;
        if(!"review".equals(reviewMode)&&!"review-live".equals(reviewMode))throw new IllegalArgumentException("pf.review.mode must be review or review-live");
        this.dshSource=dshSource;this.scenario=scenario;this.reviewMode=reviewMode;this.scriptedEnabled=scriptedEnabled;this.resultHoldMs=resultHoldMs;this.deadlineSeconds=jobDeadlineSeconds(reviewMode,deadlineSeconds);this.policies=policies;
        this.queueAdmission=queueAdmission;this.quotaGuard=quotaGuard;
        this.materialExcerpts = materialExcerpts == null ? new MaterialExcerptService() : materialExcerpts;
        this.materialWindowAdapter = new ReviewMaterialWindowAdapter(mapper, this.materialExcerpts);
        this.reportViewSupport = new ReviewReportViewSupport(db, mapper);
    }
    QuestionReviewService(JdbcTemplate db,TransactionTemplate tx,ObjectMapper mapper,JobLease leases,AgentService bridge,MaterialService materials,PracticeService practice,
            String dshSource,String scenario,String reviewMode,boolean scriptedEnabled,int resultHoldMs,int deadlineSeconds,
            PolicySnapshots policies,ReviewDraftContract contract,QueueAdmissionService queueAdmission,QuotaGuardService quotaGuard,
            MaterialExcerptService materialExcerpts) {
        this(db,tx,mapper,leases,bridge,materials,practice,dshSource,scenario,reviewMode,scriptedEnabled,resultHoldMs,
                deadlineSeconds,policies,contract,queueAdmission,quotaGuard,materialExcerpts,null,null);
    }
    QuestionReviewService(JdbcTemplate db,TransactionTemplate tx,ObjectMapper mapper,JobLease leases,AgentService bridge,MaterialService materials,PracticeService practice,
            String dshSource,String scenario,String reviewMode,boolean scriptedEnabled,int resultHoldMs,int deadlineSeconds,
            PolicySnapshots policies,ReviewDraftContract contract,
            @Nullable QueueAdmissionService queueAdmission,@Nullable QuotaGuardService quotaGuard) {
        this(db,tx,mapper,leases,bridge,materials,practice,dshSource,scenario,reviewMode,scriptedEnabled,resultHoldMs,deadlineSeconds,policies,contract,queueAdmission,quotaGuard,null);
    }
    QuestionReviewService(JdbcTemplate db,TransactionTemplate tx,ObjectMapper mapper,JobLease leases,AgentService bridge,MaterialService materials,PracticeService practice,
            String dshSource,String scenario,String reviewMode,boolean scriptedEnabled,int resultHoldMs,int deadlineSeconds,
            PolicySnapshots policies,ReviewDraftContract contract) {
        this(db,tx,mapper,leases,bridge,materials,practice,dshSource,scenario,reviewMode,scriptedEnabled,resultHoldMs,deadlineSeconds,policies,contract,null,null,null);
    }
    static int jobDeadlineSeconds(String mode,int configuredSeconds) {
        int bounded=Math.max(60,Math.min(900,configuredSeconds));
        return ScenarioRegistry.liveModeName(mode)?Math.max(900,bounded):bounded;
    }
    /**
     * PF-JOURNEY-01: loop back to this process so the served-set and the publish share one JVM.
     *
     * <p>PF-REPORT-01 C: there is no fallback. The old one returned the configured bridge URL when
     * this process had no port, which is exactly the split deployment that produced
     * SERVED_SET_LOST; {@link #requireOwnBridgePort} now makes that state impossible to reach.
     */
    private String reviewBridgeUrl(){
        int port=localPort;
        if(configuredPort<=0||port<=0)throw new IllegalStateException("PF-REVIEW-BRIDGE-PORT 复盘需要正数配置端口与本进程实际 HTTP 端口");
        return "http://127.0.0.1:"+port;
    }

    /** Capture configuration separately: an allocated port must not hide configured server.port=0. */
    @EventListener
    void onWebServerReady(WebServerInitializedEvent event){
        localPort=event.getWebServer().getPort();
        configuredPort=event.getApplicationContext().getEnvironment().getProperty("server.port",Integer.class,localPort);
    }

    /**
     * PF-REPORT-01 C: a review needs its own HTTP port, so a worker started without a web server
     * must fail instead of running reviews that will all fail at publish time.
     *
     * <p>Both review modes require a positive configuration and an actual local binding.
     */
    @EventListener(ApplicationReadyEvent.class)
    void requireOwnBridgePort(){
        if(configuredPort>0&&localPort>0)return;
        throw new IllegalStateException("PF-REVIEW-BRIDGE-PORT 复盘模式（"+reviewMode+"）需要本进程 HTTP 端口来承载内部桥："
                +"attemptServed 在本进程内存里，取转写与发布必须在同一个 JVM。请不要以 spring.main.web-application-type=none 启动该角色，"
                +"也不要关闭 web 环境；server.port 必须配置为正数，0 即使分配到端口也不接受。");
    }

    /**
     * PF-PROVENANCE-01 B: one place decides what "synthetic" means for this process, and every
     * caller that needs the answer calls this instead of repeating the expression. A live run
     * (`review-live`) is a real provider; the scripted path is a synthetic draft.
     */
    boolean syntheticModel(){return !ScenarioRegistry.liveModeName(reviewMode);}

    record Input(String jobId,String sourceId,long revision,String hash,long speakerRevision,long outlineRevision,String outlineHash,
        String mediaId,long mediaVersion,long owner,MaterialService.Selection selection,List<PracticeService.Answer> answers,
        String ruleVersion,String modelVersion,String toolVersion) {
        Input(String jobId,String sourceId,long revision,String hash,long speakerRevision,long outlineRevision,String outlineHash,
            String mediaId,long mediaVersion,long owner){this(jobId,sourceId,revision,hash,speakerRevision,outlineRevision,outlineHash,mediaId,mediaVersion,owner,
                new MaterialService.Selection(0,List.of()),List.of(),RULE,MODEL,TOOL);}
    }
    private static String sha(String text) {
        try{return java.util.HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8)));}
        catch(Exception error){throw new IllegalStateException(error);}
    }
    private static boolean yes(Object value){return Boolean.TRUE.equals(value)||value instanceof Number number&&number.intValue()==1;}
    private Input input(String jobId) {
        var rows=db.queryForList("SELECT i.source_id,i.source_revision,i.source_sha256,i.speaker_revision,i.outline_revision,i.outline_sha256,i.selection_revision,i.materials_json,i.practice_json,i.rule_version,i.model_version,i.tool_version,j.media_id,j.media_version,j.owner_id FROM pf_review_input i JOIN pf_job j ON j.id=i.job_id WHERE i.job_id=?",jobId);
        if(rows.size()!=1)throw ApiError.missing();var row=rows.getFirst();
        try{return new Input(jobId,(String)row.get("source_id"),((Number)row.get("source_revision")).longValue(),(String)row.get("source_sha256"),
                ((Number)row.get("speaker_revision")).longValue(),((Number)row.get("outline_revision")).longValue(),
                (String)row.get("outline_sha256"),(String)row.get("media_id"),((Number)row.get("media_version")).longValue(),
                ((Number)row.get("owner_id")).longValue(),new MaterialService.Selection(((Number)row.get("selection_revision")).longValue(),
                    parseMaterials((String)row.get("materials_json"))),
                    mapper.readValue((String)row.get("practice_json"),new TypeReference<List<PracticeService.Answer>>(){}),
                    (String)row.get("rule_version"),(String)row.get("model_version"),(String)row.get("tool_version"));}
        catch(Exception error){throw new IllegalStateException("stored review snapshot invalid",error);}
    }
    private List<Map<String,Object>> parseMaterials(String json) throws Exception{
        List<Map<String,Object>> result=new ArrayList<>();JsonNode array=mapper.readTree(json);
        if(!array.isArray()||array.size()>5)throw new IllegalStateException("material snapshot invalid");
        for(JsonNode item:array) {
            result.add(Map.of("material_id",item.path("material_id").asText(),
                    "revision",item.path("revision").asLong(),"sha256",item.path("sha256").asText()));
        }
        return result;
    }
    private Map<String,Object> current(long owner,String mediaId,boolean lock) {
        var rows=db.queryForList("SELECT m.content_version,m.content_sha256,s.id AS source_id,s.current_revision,r.content_sha256 AS source_sha256,r.speaker_revision,COALESCE(o.current_revision,0) AS outline_revision FROM pf_media m JOIN pf_transcript_source s ON s.media_id=m.id AND s.media_version=m.content_version JOIN pf_transcript_revision r ON r.source_id=s.id AND r.revision=s.current_revision LEFT JOIN pf_review_outline o ON o.source_id=s.id WHERE m.id=? AND m.owner_id=? AND m.status='ACTIVE'"+(lock?" FOR UPDATE":""),mediaId,owner);
        if(rows.size()!=1)throw ApiError.missing();return rows.getFirst();
    }
    private String outlineHash(String source,long revision) {
        if(revision==0)return sha("[]");
        var rows=db.queryForList("SELECT content_sha256,content_json FROM pf_review_outline_revision WHERE source_id=? AND revision=?",source,revision);
        if(rows.size()!=1)throw ApiError.conflict("outline revision unavailable");var row=rows.getFirst();
        if(!sha((String)row.get("content_json")).equals(row.get("content_sha256")))throw ApiError.conflict("outline hash changed");
        return (String)row.get("content_sha256");
    }
    Map<String,Object> accept(long owner,String mediaId,String idem) {
        if(idem==null||!idem.matches("[A-Za-z0-9_-]{8,100}"))throw ApiError.bad("invalid idempotency key");
        if(dshSource.isBlank()||(!scriptedEnabled&&!ScenarioRegistry.liveModeName(reviewMode)))throw new ApiError(HttpStatus.SERVICE_UNAVAILABLE,"REVIEW_MODEL_UNCONFIGURED");
        QuotaGuardService.Reservation reservation=quotaGuard==null?null:quotaGuard.reserve(owner,"review");
        boolean createdNew=false;
        boolean[] inserted=new boolean[1];
        try{
            Map<String,Object> response=tx.execute(state->{
                if(queueAdmission!=null)queueAdmission.lockLane("REVIEW");
                var row=current(owner,mediaId,true);String source=(String)row.get("source_id");
                long revision=((Number)row.get("current_revision")).longValue(),speaker=((Number)row.get("speaker_revision")).longValue(),
                        outline=((Number)row.get("outline_revision")).longValue(),mediaVersion=((Number)row.get("content_version")).longValue();
                String sourceHash=(String)row.get("source_sha256"),outlineHash=outlineHash(source,outline);
                requireCompatibleOutline(source,outline,revision);
                var selected=materials.selection(owner,mediaId,true);
                if(!materials.matches(owner,mediaId,selected,true))throw ApiError.conflict("MATERIAL_SOURCE_STALE");
                var answers=practice.snapshot(owner,mediaId,revision,outline,true);
                String selectionJson,practiceJson;
                try{selectionJson=mapper.writeValueAsString(selected.materials());practiceJson=mapper.writeValueAsString(answers);}
                catch(Exception error){throw new IllegalStateException(error);}
                if(selectionJson.length()>1000)throw ApiError.bad("MATERIAL_SELECTION_LARGE");
                String digest=sha(row.get("content_sha256")+"|"+mediaVersion+"|"+source+"|"+revision+"|"+sourceHash+"|"+speaker+"|"+outline+"|"+outlineHash+"|"+RULE+"|"+MODEL+"|"+TOOL+"|"+selected.revision()+"|"+selectionJson+"|"+practiceJson);
                var prior=db.queryForList("SELECT id,request_digest FROM pf_job WHERE owner_id=? AND operation='REVIEW' AND media_id=? AND media_version=? AND idempotency_key=?",owner,mediaId,mediaVersion,idem);
                if(!prior.isEmpty()){if(!digest.equals(prior.getFirst().get("request_digest")))throw ApiError.conflict("idempotency key changed input");
                    return Map.of("task_id",prior.getFirst().get("id"),"status","existing");}
                if(queueAdmission!=null)queueAdmission.admitInCurrentTx(owner,"REVIEW");
                String id=UUID.randomUUID().toString();
                db.update("INSERT INTO pf_job(id,owner_id,media_id,media_version,operation,idempotency_key,request_digest,status,deadline_at) VALUES(?,?,?,?,'REVIEW',?,?,'QUEUED',DATE_ADD(NOW(3),INTERVAL ? SECOND))",id,owner,mediaId,mediaVersion,idem,digest,deadlineSeconds);
                policies.record(id,reviewMode);
                db.update("INSERT INTO pf_review_input(job_id,source_id,source_revision,source_sha256,speaker_revision,outline_revision,outline_sha256,rule_version,model_version,tool_version,materials_json,selection_revision,practice_json) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?)",
                        id,source,revision,sourceHash,speaker,outline,outlineHash,RULE,MODEL,TOOL,selectionJson,selected.revision(),practiceJson);
                db.update("INSERT INTO pf_outbox(job_id) VALUES(?)",id);
                inserted[0]=true;
                return Map.of("task_id",id,"status","QUEUED","source_revision",revision,"outline_revision",outline,"synthetic_model",syntheticModel());
            });
            createdNew=inserted[0];
            return response;
        }catch(DuplicateKeyException error){throw ApiError.conflict("concurrent idempotency request");}
        finally{if(!createdNew&&quotaGuard!=null)quotaGuard.refund(reservation);}
    }
    @Override
    public Map<String,Object> incrementalPlan(long ownerId, String mediaId) {
        // Read-only preview: never acquire 9-table FOR UPDATE locks on GET /incremental-plan.
        var row = current(ownerId, mediaId, false);
        String source = (String) row.get("source_id");
        long revision = (long) row.get("current_revision");
        long outline = (long) row.get("outline_revision");
        if (outline == 0) throw ApiError.conflict("OUTLINE_STALE_RESET_REQUIRED");
        var snapshot = snapshot(ownerId, mediaId, source, revision, (long) row.get("speaker_revision"), outline,
                materials.selection(ownerId, mediaId, false), practice.snapshot(ownerId, mediaId, revision, outline, false),
                outlineContent(source, outline).path("groups"), segments(source, revision));
        return reuse.planIncrementalReuse(snapshot, false).view();
    }

    private Snapshot snapshot(long owner, String mediaId, String source, long revision, long speaker, long outline,
                              MaterialService.Selection selection, List<PracticeService.Answer> answers,
                              JsonNode groups, List<Map<String,Object>> segments) {
        var practiceByQuestion = new HashMap<String,ReviewIncrementalReuseService.Practice>();
        for (var answer : answers) {
            practiceByQuestion.put(answer.question_id(), new ReviewIncrementalReuseService.Practice(answer.revision(), answer.sha256()));
        }
        return new Snapshot(owner, mediaId, source, revision, speaker, outline, selection.revision(), selection.materials(),
                practiceByQuestion, RULE, MODEL, TOOL, effectiveModelRoute(), reuse.segmentDigests(groups, segments));
    }

    private String effectiveModelRoute() {
        boolean live = ScenarioRegistry.liveModeName(reviewMode);
        String provider = live ? "deepseek-official" : "pf-scripted";
        String model = live ? System.getenv().getOrDefault("PF_AGENT_MODEL_NAME", "deepseek-flash") : "pf-scripted";
        return reviewMode + ":" + provider + ":" + model;
    }

    private Snapshot snapshot(Input input, JsonNode groups, List<Map<String,Object>> segments) {
        return snapshot(input.owner(), input.mediaId(), input.sourceId(), input.revision(), input.speakerRevision(),
                input.outlineRevision(), input.selection(), input.answers(), groups, segments);
    }

    void prepareReuse(String attempt, Input input) {
        if (reuse == null) return;
        var groups = outlineContent(input.sourceId(), input.outlineRevision()).path("groups");
        var plan = reuse.planIncrementalReuse(snapshot(input, groups, segments(input.sourceId(), input.revision())));
        // A manual refresh with identical inputs still asks for a fresh draft. Only partial hits narrow the tool.
        if (!plan.recomputeQuestionIds().isEmpty()) attemptPlans.put(attempt, plan);
    }

    private List<Map<String,Object>> remainingSegments(List<Map<String,Object>> segments, JsonNode groups, ReusePlan plan) {
        var allowed = new HashSet<String>();
        for (var group : groups) {
            if (!plan.recomputeQuestionIds().contains(group.path("id").asText())) continue;
            for (var ref : group.path("question_ids")) allowed.add(ref.asText());
            for (var ref : group.path("answer_ids")) allowed.add(ref.asText());
        }
        return segments.stream().filter(segment -> allowed.contains(segment.get("id"))).toList();
    }

    private ArrayNode remainingGroups(JsonNode groups, ReusePlan plan) {
        var pending = mapper.createArrayNode();
        for (var group : groups) {
            if (plan.recomputeQuestionIds().contains(group.path("id").asText())) pending.add(group);
        }
        return pending;
    }

    private JsonNode dispatch(Input input, String attempt, JobLease.Claim claim, PolicySnapshots.ReviewBound policy,
                              JsonNode spec) throws Exception {
        if (ledger == null) return bridge.invoke(spec, claim);
        String scope = "INTERVIEW_REVIEW";
        var lease = Duration.ofSeconds(30);
        ledger.ensureBudget(input.owner(), scope, 1_000_000L);
        String call = tx.execute(status -> {
            var live = db.queryForList("""
                    SELECT id FROM pf_job WHERE id=? AND epoch=? AND claim_token=? AND status='RUNNING'
                    AND cancel_requested=FALSE AND lease_until>NOW(3) AND deadline_at>NOW(3) FOR UPDATE
                    """, input.jobId(), claim.epoch(), claim.token());
            if (live.isEmpty()) throw new IllegalStateException("review claim lost");
            ledger.recoverBeforeRetry(input.jobId(), input.owner(), scope);
            String id = ledger.prepareCall(input.owner(), scope, input.jobId(), attempt, claim.epoch(), 1,
                    sha(spec.toString()), policy.provider(), policy.model());
            if (!ledger.markDispatching(id, attempt, claim.epoch(), lease)) throw new IllegalStateException("dispatch lost");
            return id;
        });
        long start = System.nanoTime();
        JsonNode result = bridge.invoke(spec, claim, () -> leases.renew(claim)
                && ledger.renewLease(call, attempt, claim.epoch(), lease));
        var usage = result.path("usage");
        boolean reported = usage.path("input").canConvertToLong() && usage.path("output").canConvertToLong()
                && usage.path("total").canConvertToLong();
        var ttft = result.path("runtime_metrics").path("ttft_ms");
        int elapsed = Math.toIntExact(Duration.ofNanos(System.nanoTime() - start).toMillis());
        if (!ledger.stageResult(call, attempt, claim.epoch(), reported ? "REPORTED" : "UNKNOWN",
                reported ? usage.path("input").asLong() : null, reported ? usage.path("output").asLong() : null,
                reported ? usage.path("total").asLong() : null, result.path("response_model").asText(null),
                ttft.canConvertToInt() ? ttft.asInt() : null, elapsed) || !ledger.commitCall(call, attempt, claim.epoch(), 1)) {
            throw new IllegalStateException("review call lease lost");
        }
        return result;
    }

    void run(String id) {
        JobLease.Claim claim=leases.claim(id);if(claim==null)return;
        String attempt=UUID.randomUUID().toString(),run=UUID.randomUUID().toString();
        try {
            Input input=input(id);requireCurrentProtocol(input);byte[] random=new byte[32];new SecureRandom().nextBytes(random);
            PolicySnapshots.ReviewBound policy=policies.review(id);
            // PF-MR2-01: the budget comes from the admission deadline, never from the policy window.
            long remaining=attemptDeadlineMillis(policy.effectiveDeadline(),claim.remaining(),Instant.now());
            long grantMicros=grantLifetimeMicros(remaining);
            String grant=Base64.getUrlEncoder().withoutPadding().encodeToString(random);
            db.update("INSERT INTO pf_agent_grant(attempt_id,job_id,epoch,claim_token,token_sha256,run_id,expires_at) VALUES(?,?,?,?,?,?,LEAST((SELECT deadline_at FROM pf_job WHERE id=?),DATE_ADD(NOW(3),INTERVAL ? MICROSECOND)))",
                    attempt,id,claim.epoch(),claim.token(),sha(grant),run,id,grantMicros);
            Map<String,Object> spec=new LinkedHashMap<>();spec.put("task_id",id);spec.put("run_id",run);spec.put("attempt_id",attempt);
            spec.put("execution_epoch",claim.epoch());spec.put("claim_token",claim.token());spec.put("owner_id",String.valueOf(input.owner()));
            spec.put("case_id",input.mediaId());spec.put("source_id",input.sourceId());spec.put("source_revision",input.revision());
            spec.put("source_sha256",input.hash());spec.put("speaker_revision",input.speakerRevision());spec.put("rule_version",RULE);spec.put("tool_version",TOOL);
            spec.put("deadline_ms",remaining);spec.put("dsh_source",dshSource);
            spec.put("bridge_url",reviewBridgeUrl());spec.put("grant_token",grant);spec.put("home_path",AgentService.ownedHome(attempt).toString());
            spec.put("mode",reviewMode);spec.put("scenario",scenario);
            spec.put("execution_policy",policy.execution().wire());spec.put("policy_hash",policy.hash());
            String expectedProvider=syntheticModel()?"pf-scripted":"deepseek-official";
            if(!expectedProvider.equals(policy.provider()))throw new IllegalStateException("EXECUTION_POLICY_INVALID");
            if(resultHoldMs>0)spec.put("result_hold_ms",resultHoldMs);
            prepareReuse(attempt, input);
            JsonNode outcome=dispatch(input, attempt, claim, policy, mapper.valueToTree(spec));
            try {policy.execution().requireDelivery(outcome,policy.hash());}
            catch(ReviewDraftRejection.Rejected rejected) {
                // PF-MR2-08 C3: the one diagnostic for a draft the worker rejected, with or without field
                // names. Names, enums and counts only (ReviewDraftRejection); review_failed below still runs.
                log.warn("review_draft_rejected {}",rejected.rejection().logFields(id,attempt));
                throw rejected;
            }
            if(!bridge.validResult(outcome)||!policy.provider().equals(outcome.path("provider").asText())||
                    !policy.model().equals(outcome.path("model").asText())) {throw new IllegalStateException("EXECUTION_ENVELOPE_INVALID");}
            if(!id.equals(outcome.path("task_id").asText())||!run.equals(outcome.path("run_id").asText())||
                    !attempt.equals(outcome.path("attempt_id").asText())||outcome.path("execution_epoch").asLong()!=claim.epoch()||
                    !outcome.path("cleanup").path("tree_stop_confirmed").asBoolean()||!outcome.path("cleanup").path("home_removed").asBoolean()||
                    outcome.path("registered_tools").size()!=1||
                    // PF-LV-12S: "exactly the tool the REVIEW scenario declares", not a literal name.
                    !policies.toolForOperation("REVIEW").equals(outcome.path("registered_tools").path(0).asText())) {throw new IllegalStateException("review bridge outcome rejected");}
            String reason=outcome.path("validation").path("reason").asText("");
            // PF-PROMPT-01 B: a warning for now, not a block; the run still reads only what it read.
            if(outcome.path("validation").path("evidence_incomplete").asBoolean()) {log.warn("review_evidence_incomplete task_id={} reason={}",id,reason);}
            // PF-MR2-08 C3: the former review_draft_invalid branch is folded into review_draft_rejected
            // above. requireDelivery only returns for validation.usable=true, so it was unreachable here.
            // The route is signed configuration. Response identity is independent and may be unrecorded.
            // PF-MR2-04 A: `usage` sits at the frame's top level (bridge.mjs:18), not under `execution`;
            // a frame without provider counters stays absent instead of being filled with zeros.
            Observed observed=new Observed(policy.provider(),policy.model(),outcome.path("execution").path("requests_admitted").asInt(-1),
                    outcome.path("response_model").asText("unrecorded"),outcome.path("usage"));
            JsonNode published=publish(claim,input,attempt,run,outcome.path("draft"),observed,policy.effectiveDeadline());
            log.info("review_published task_id={} questions={} refs_dropped={} points_dropped={} model_calls={} tool_calls={} provider={} model={}",
                    id,published.path("questions").size(),published.path("refs_dropped").asInt(),published.path("points_dropped").asInt(),
                    observed.modelCalls(),outcome.path("validation").path("tool_calls").asInt(-1),observed.provider(),observed.model());
        } catch(Exception error) {
            String code=ReviewReportViewSupport.reviewFailureCode(error.getMessage());
            // PF-LV-M1 D2: the message can carry a bridge diagnostic or provider text; mask credentials before logging.
            log.warn("review_failed task_id={} classification={} code={} message={}",id,error.getClass().getSimpleName(),code,
                    LogRedactor.redact(error.getMessage()));
            leases.fail(claim,code);
        } finally {attemptPlans.remove(attempt);attemptServed.remove(attempt);db.update("UPDATE pf_agent_grant SET state='CLOSED' WHERE attempt_id=? AND state IN ('ACTIVE','READY')",attempt);}
    }
    JsonNode authorized(String attempt,String token,String mediaId,String ownerId) {
        return authorized(attempt,token,mediaId,ownerId,(String)null);
    }
    JsonNode authorized(String attempt,String token,String mediaId,String ownerId,String cursor) {
        if(token==null||token.length()<40)throw ApiError.unauthorized();
        var grantRows=db.queryForList("SELECT state,TIMESTAMPDIFF(MICROSECOND,expires_at,NOW(3)) AS expired_micros FROM pf_agent_grant WHERE attempt_id=? AND token_sha256=?",attempt,sha(token));
        requireActiveGrant(grantRows);
        var rows=db.queryForList("SELECT i.job_id,i.source_id,i.source_revision,i.source_sha256,i.speaker_revision,i.outline_revision,i.outline_sha256,j.owner_id,j.media_id FROM pf_agent_grant g JOIN pf_job j ON j.id=g.job_id JOIN pf_review_input i ON i.job_id=j.id JOIN pf_transcript_source s ON s.id=i.source_id JOIN pf_transcript_revision r ON r.source_id=s.id AND r.revision=i.source_revision JOIN pf_media m ON m.id=j.media_id WHERE g.attempt_id=? AND g.token_sha256=? AND g.state='ACTIVE' AND g.expires_at>NOW(3) AND j.operation='REVIEW' AND j.epoch=g.epoch AND j.claim_token=g.claim_token AND j.status='RUNNING' AND j.lease_until>NOW(3) AND j.deadline_at>NOW(3) AND j.cancel_requested=FALSE AND j.owner_id=s.owner_id AND j.owner_id=m.owner_id AND s.media_id=j.media_id AND s.media_version=j.media_version AND s.current_revision=i.source_revision AND r.content_sha256=i.source_sha256 AND r.speaker_revision=i.speaker_revision AND m.status='ACTIVE' AND m.content_version=j.media_version AND COALESCE((SELECT current_revision FROM pf_review_outline WHERE source_id=s.id),0)=i.outline_revision",attempt,sha(token));
        if(rows.size()!=1){
            log.warn("review_grant_preconditions_mismatch attempt_id={} condition={} code=RESOURCE_NOT_FOUND",
                    attempt,firstFailedGrantCondition(attempt,sha(token)));
            throw ApiError.missing();
        }var row=rows.getFirst();
        if(!ownerId.equals(String.valueOf(row.get("owner_id")))||!mediaId.equals(row.get("media_id")))throw ApiError.missing();
        Input bound=input((String)row.get("job_id"));
        requireCurrentProtocol(bound);
        if(!materials.matches(bound.owner(),bound.mediaId(),bound.selection())||
                !practice.matches(bound.owner(),bound.mediaId(),bound.revision(),bound.outlineRevision(),bound.answers(),false)) {
            throw ApiError.conflict("REVIEW_INPUT_STALE");
        }
        String source=(String)row.get("source_id");long revision=((Number)row.get("source_revision")).longValue(),outline=((Number)row.get("outline_revision")).longValue();
        requireCompatibleOutline(source,outline,revision);
        if(!outlineHash(source,outline).equals(row.get("outline_sha256")))throw ApiError.conflict("outline changed");
        var segments=segments(source,revision);String hash=TranscriptService.hash(toSegmentRecords(segments));
        if(!hash.equals(row.get("source_sha256")))throw ApiError.conflict("transcript source hash changed");
        JsonNode outlineNode = outline > 0 ? outlineContent(source, outline) : null;
        var plan = attemptPlans.get(attempt);
        boolean partialReuse = plan != null && !plan.reusableQuestions().isEmpty();
        if (plan != null) {
            segments = remainingSegments(segments, outlineNode.path("groups"), plan);
            ((ObjectNode) outlineNode).set("groups", remainingGroups(outlineNode.path("groups"), plan));
        }
        TranscriptWindow.Page window=TranscriptWindow.page(segments,cursor,TranscriptWindow.budget(System.getenv("PF_TOOL_CHAR_BUDGET")));
        var served=attemptServed.computeIfAbsent(attempt,key->ConcurrentHashMap.newKeySet());
        for(var segment:window.segments())served.add((String)segment.get("id"));
        List<Map<String, Object>> authorizedMaterials = materials.authorized(bound.owner(), bound.mediaId(), bound.selection());
        Map<String,Object> content=new LinkedHashMap<>();content.put("source_id",source);content.put("source_revision",revision);
        content.put("outline_revision",outline);
        // PF-HARNESS-01 C: the full transcript stays authoritative; only this response is paged.
        content.put("segments",window.segments());content.put("total_segments",window.totalSegments());
        content.put("returned_segments",window.returnedSegments());content.put("next_cursor",window.nextCursor());
        content.put("truncated",window.truncated());content.put("char_budget",window.charBudget());
        content.put("materials",authorizedMaterials);
        content.put("practice_answers",bound.answers().stream()
                .filter(answer -> plan == null || !plan.reusableQuestions().containsKey(answer.question_id())).toList());
        if(outlineNode!=null)content.put("outline",outlineNode);
        if (partialReuse && outlineNode != null) {
            ArrayNode parentContext = mapper.createArrayNode();
            for (JsonNode group : outlineNode.path("groups")) {
                String parentId = group.path("parent_id").asText("");
                if (parentId.isBlank() || plan.reusableQuestions().get(parentId) == null) continue;
                var parent = plan.reusableQuestions().get(parentId);
                ObjectNode item = parentContext.addObject().put("id", parentId);
                StringBuilder qText = new StringBuilder();
                for (JsonNode qRef : parent.question().path("question_refs")) {
                    String t = qRef.path("text").asText("");
                    if (!t.isBlank()) {
                        if (!qText.isEmpty()) qText.append(' ');
                        qText.append(t);
                    }
                }
                String summary = !qText.isEmpty() ? qText.toString()
                        : parent.question().path("advice").asText(parent.question().path("reason").asText(""));
                item.put("question_summary", summary);
                item.set("covered_summary", parent.question().path("covered_points").deepCopy());
                item.set("gap_summary", parent.question().path("gaps").deepCopy());
            }
            if (!parentContext.isEmpty()) content.put("reused_parent_context", parentContext);
        }
        return boundEvidencePagePayload(content, authorizedMaterials, segments, window.segments(), outlineNode, partialReuse);
    }

    /**
     * PF-S5-AUDIT-01 S1: keep the review evidence page strictly below the 262,144-byte DSH tool
     * limit by delegating windowing and excerpting to {@link ReviewMaterialWindowAdapter}.
     */
    private JsonNode boundEvidencePagePayload(
            Map<String, Object> content,
            List<Map<String, Object>> authorizedMaterials,
            List<Map<String, Object>> allSegments,
            List<Map<String, Object>> pageSegments,
            @Nullable JsonNode outlineNode) {
        return materialWindowAdapter.boundEvidencePagePayload(
                content, authorizedMaterials, allSegments, pageSegments, outlineNode);
    }

    private JsonNode boundEvidencePagePayload(
            Map<String, Object> content, List<Map<String, Object>> authorizedMaterials,
            List<Map<String, Object>> allSegments, List<Map<String, Object>> pageSegments,
            @Nullable JsonNode outlineNode, boolean forceExcerpt) {
        return materialWindowAdapter.boundEvidencePagePayload(
                content, authorizedMaterials, allSegments, pageSegments, outlineNode, forceExcerpt);
    }
    static void requireActiveGrant(List<Map<String,Object>> rows) {
        if(rows.size()!=1)throw new ApiError(HttpStatus.NOT_FOUND,"ATTEMPT_UNKNOWN");
        var row=rows.getFirst();
        Number expired=(Number)row.get("expired_micros");
        if(expired!=null&&expired.longValue()>=0){
            long seconds=expired.longValue()/1_000_000;
            throw new ApiError(HttpStatus.GONE,"GRANT_EXPIRED 已过期 "+seconds+" 秒");
        }
        if(!"ACTIVE".equals(row.get("state")))throw new ApiError(HttpStatus.CONFLICT,"ATTEMPT_ALREADY_RETURNED");
    }
    /** Read-only diagnostics for a race or stale input after the grant precheck; the authorization query stays authoritative. */
    private int firstFailedGrantCondition(String attempt,String tokenHash) {
        var rows=db.queryForList("""
                SELECT
                  CASE WHEN g.state='ACTIVE' AND g.expires_at>NOW(3) THEN 1 ELSE 0 END AS c1,
                  CASE WHEN j.id IS NOT NULL AND j.operation='REVIEW' AND j.epoch=g.epoch
                    AND j.claim_token=g.claim_token AND j.status='RUNNING' AND j.lease_until>NOW(3)
                    AND j.deadline_at>NOW(3) AND j.cancel_requested=FALSE THEN 1 ELSE 0 END AS c2,
                  CASE WHEN i.job_id IS NOT NULL AND s.id IS NOT NULL AND j.owner_id=s.owner_id
                    AND s.media_id=j.media_id AND s.media_version=j.media_version
                    AND s.current_revision=i.source_revision THEN 1 ELSE 0 END AS c3,
                  CASE WHEN r.source_id IS NOT NULL AND r.content_sha256=i.source_sha256
                    AND r.speaker_revision=i.speaker_revision THEN 1 ELSE 0 END AS c4,
                  CASE WHEN m.id IS NOT NULL AND m.status='ACTIVE' AND m.owner_id=j.owner_id
                    AND m.content_version=j.media_version THEN 1 ELSE 0 END AS c5,
                  CASE WHEN COALESCE((SELECT current_revision FROM pf_review_outline WHERE source_id=s.id),0)
                    =i.outline_revision THEN 1 ELSE 0 END AS c6
                FROM pf_agent_grant g
                LEFT JOIN pf_job j ON j.id=g.job_id
                LEFT JOIN pf_review_input i ON i.job_id=j.id
                LEFT JOIN pf_transcript_source s ON s.id=i.source_id
                LEFT JOIN pf_transcript_revision r ON r.source_id=s.id AND r.revision=i.source_revision
                LEFT JOIN pf_media m ON m.id=j.media_id
                WHERE g.attempt_id=? AND g.token_sha256=?
                """,attempt,tokenHash);
        if(rows.size()!=1)return 1;
        for(int number=1;number<=6;number++) {
            if(((Number)rows.getFirst().get("c"+number)).intValue()!=1)return number;
        }
        return 0; // All sampled checks passed; the authoritative query saw a concurrent change.
    }
    void ready(String attempt,String token,String mediaId,String ownerId) {
        authorized(attempt,token,mediaId,ownerId);
        if(db.update("UPDATE pf_agent_grant SET state='READY' WHERE attempt_id=? AND token_sha256=? AND state='ACTIVE'",attempt,sha(token))!=1) {
            throw ApiError.conflict("attempt already returned");
        }
    }
    private List<Map<String,Object>> segments(String source,long revision) {
        return db.query("SELECT segment_id,start_ms,end_ms,text_content,speaker_id,role_name,track_index,confidence FROM pf_transcript_segment WHERE source_id=? AND revision=? ORDER BY start_ms,segment_id",(rs,n)->{
            Map<String,Object> segment=new LinkedHashMap<>();segment.put("id",rs.getString(1));segment.put("start_ms",rs.getLong(2));
            segment.put("end_ms",rs.getLong(3));segment.put("text",rs.getString(4));segment.put("speaker_id",rs.getString(5));
            segment.put("role",rs.getString(6));segment.put("track",rs.getInt(7));segment.put("confidence",rs.getObject(8,Double.class));return segment;
        },source,revision);
    }
    private String toSegmentRecords(List<Map<String,Object>> segments) {
        var records=segments.stream().map(s->new TranscriptService.Segment((String)s.get("id"),((Number)s.get("start_ms")).longValue(),
                ((Number)s.get("end_ms")).longValue(),(String)s.get("text"),(String)s.get("speaker_id"),(String)s.get("role"),
                ((Number)s.get("track")).intValue(),(Double)s.get("confidence"))).toList();
        try{return mapper.writeValueAsString(records);}catch(Exception error){throw new IllegalStateException(error);}
    }
    private JsonNode outlineContent(String source,long revision) {
        var rows=db.queryForList("SELECT content_json FROM pf_review_outline_revision WHERE source_id=? AND revision=?",source,revision);
        if(rows.size()!=1)throw ApiError.missing();try{return mapper.readTree((String)rows.getFirst().get("content_json"));}
        catch(Exception error){throw new IllegalStateException(error);}
    }
    /**
     * PF-MR2-01: the milliseconds this attempt may still spend.
     *
     * <p>Anchored on the absolute deadline recorded at admission, so a job that waited in the queue
     * receives only what is left; the claim's lease is a second, independent cap. Zero means the
     * deadline is already gone — the caller must not start, and {@code publish} refuses the same
     * instant again so a late result cannot slip through.
     */
    static long attemptDeadlineMillis(Instant effectiveDeadline,Duration claimRemaining,Instant now) {
        long remaining=PolicySnapshots.remainingMillis(effectiveDeadline,now);
        if(remaining<=0)return 0;
        return Math.min(remaining,Math.max(1,claimRemaining.toMillis()));
    }
    static long grantLifetimeMicros(long remainingMillis) {
        if(remainingMillis<30_000)throw new IllegalStateException("EXECUTION_DEADLINE");
        return Math.multiplyExact(remainingMillis,1_000);
    }

    private JsonNode publish(JobLease.Claim claim,Input input,String attempt,String run,JsonNode draft,Observed observed,Instant effectiveDeadline) {
        requireCurrentProtocol(input);
        JsonNode[] holder=new JsonNode[1];
        Boolean saved=tx.execute(state->{
            // Lock order matches media deletion and transcript revision: media, transcript source, then job.
            var media=db.queryForList("SELECT status,content_version FROM pf_media WHERE id=? AND owner_id=? FOR UPDATE",input.mediaId(),input.owner());
            if(media.size()!=1||!"ACTIVE".equals(media.getFirst().get("status"))||((Number)media.getFirst().get("content_version")).longValue()!=input.mediaVersion())return false;
            var source=db.queryForList("SELECT s.current_revision,r.content_sha256,r.speaker_revision,COALESCE(o.current_revision,0) AS outline_revision FROM pf_transcript_source s JOIN pf_transcript_revision r ON r.source_id=s.id AND r.revision=s.current_revision LEFT JOIN pf_review_outline o ON o.source_id=s.id WHERE s.id=? AND s.media_id=? AND s.owner_id=? FOR UPDATE",input.sourceId(),input.mediaId(),input.owner());
            if(source.size()!=1)return false;var s=source.getFirst();
            if(((Number)s.get("current_revision")).longValue()!=input.revision()||!input.hash().equals(s.get("content_sha256"))||
                    ((Number)s.get("speaker_revision")).longValue()!=input.speakerRevision()||
                    ((Number)s.get("outline_revision")).longValue()!=input.outlineRevision()||!input.outlineHash().equals(outlineHash(input.sourceId(),input.outlineRevision())))return false;
            if(!materials.matches(input.owner(),input.mediaId(),input.selection(),true)||
                    !practice.matches(input.owner(),input.mediaId(),input.revision(),input.outlineRevision(),input.answers(),true)) {return false;}
            var jobs=db.queryForList("SELECT j.status,j.epoch,j.claim_token,j.lease_until>NOW(3) AS live,j.deadline_at>NOW(3) AS deadline_live,j.cancel_requested,g.state,g.expires_at>NOW(3) AS grant_live FROM pf_job j JOIN pf_agent_grant g ON g.job_id=j.id AND g.attempt_id=? WHERE j.id=? FOR UPDATE",attempt,claim.taskId());
            if(jobs.size()!=1)return false;var j=jobs.getFirst();
            if(!"RUNNING".equals(j.get("status"))||((Number)j.get("epoch")).longValue()!=claim.epoch()||!claim.token().equals(j.get("claim_token"))||
                    !yes(j.get("live"))||!yes(j.get("deadline_live"))||yes(j.get("cancel_requested"))||!"READY".equals(j.get("state"))||!yes(j.get("grant_live")))return false;
            if(PolicySnapshots.remainingMillis(effectiveDeadline,Instant.now())<=0)throw new IllegalStateException("EXECUTION_DEADLINE");
            var allSegments=segments(input.sourceId(),input.revision());
            var draftSegments=allSegments;
            JsonNode groups=input.outlineRevision()>0?outlineContent(input.sourceId(),input.outlineRevision()).path("groups"):null;
            Snapshot dependencies = reuse == null ? null : snapshot(input, groups, draftSegments);
            ReusePlan plan = attemptPlans.get(attempt);
            if (plan != null && !plan.reusableQuestions().isEmpty()) {
                var current = reuse.planIncrementalReuse(dependencies);
                if (!current.reusableQuestions().keySet().containsAll(plan.reusableQuestions().keySet())) {
                    throw new IllegalStateException("review cache changed during dispatch");
                }
                draftSegments = remainingSegments(draftSegments, groups, plan);
                groups = remainingGroups(groups, plan);
            }
            var context = new DraftContext(draftSegments,groups,Set.copyOf(attemptServed.getOrDefault(attempt,Set.of())),observed);
            ObjectNode report = (ObjectNode) validateDraft(input,draft,context);
            if (dependencies != null) {
                var ids = List.copyOf(dependencies.segmentsByQuestion().keySet());
                if (plan == null) {
                    var reasons = new LinkedHashMap<String,String>();
                    ids.forEach(id -> reasons.put(id, "FULL_REFRESH"));
                    plan = new ReusePlan(Map.of(), ids, reasons);
                }
                report = reuse.assembleAtomicReport(report, plan.reusableQuestions(), report.path("questions"), ids);
                Set<String> coveredSegmentIds = new HashSet<>();
                for (JsonNode q : report.path("questions")) {
                    for (JsonNode r : q.path("question_refs")) coveredSegmentIds.add(r.path("segment_id").asText());
                    for (JsonNode r : q.path("answer_refs")) coveredSegmentIds.add(r.path("segment_id").asText());
                }
                for (JsonNode r : report.path("unassigned_refs")) coveredSegmentIds.add(r.path("segment_id").asText());
                coveredSegmentIds.remove("");
                report.put("uncovered_segments", Math.max(0, allSegments.size() - coveredSegmentIds.size()));
                ObjectNode audit = mapper.valueToTree(plan.view());
                ObjectNode origins = audit.putObject("source_job_ids");
                plan.reusableQuestions().forEach((id, hit) -> origins.put(id, hit.sourceJobId()));
                report.set("incremental_reuse", audit);
            }
            ReviewProvenance.attach(mapper,report,input,observed,transcriptMetadata(input));
            // PF-STABLE-01 B: the per-question degradation list is logged, not silently applied.
            if(report.path("refs_dropped").asInt()>0||!report.path("degradations").isEmpty()) {
                log.info("review_degradations task_id={} refs_dropped={} uncovered_segments={} degraded_questions={}",claim.taskId(),
                        report.path("refs_dropped").asInt(),report.path("uncovered_segments").asInt(),report.path("degradations").size());
            }
            holder[0]=report;
            String json;try{json=mapper.writeValueAsString(report);}catch(Exception error){throw new IllegalStateException(error);}
            db.update("INSERT INTO pf_review_result(job_id,attempt_id,run_id,epoch,source_id,source_revision,source_sha256,outline_revision,outline_sha256,report_json) VALUES(?,?,?,?,?,?,?,?,?,?)",
                    claim.taskId(),attempt,run,claim.epoch(),input.sourceId(),input.revision(),input.hash(),input.outlineRevision(),input.outlineHash(),json);
            if (dependencies != null) reuse.indexPublishedReport(dependencies, claim.taskId(), report);
            if(!fencedPublish(claim, json)) {
                throw new IllegalStateException("review terminal update failed");
            }
            db.update("UPDATE pf_agent_grant SET state='CLOSED' WHERE attempt_id=?",attempt);return true;
        });
        if(!Boolean.TRUE.equals(saved))throw new IllegalStateException("review publication qualification lost");
        return holder[0];
    }

    private boolean fencedPublish(JobLease.Claim claim, String json) {
        return db.update(
                "UPDATE pf_job SET status='SUCCEEDED',result_json=?,claim_token=NULL,lease_until=NULL,updated_at=NOW(3) "
                        + "WHERE id=? AND epoch=? AND claim_token=? AND status='RUNNING' "
                        + "AND cancel_requested=FALSE AND lease_until>NOW(3) AND deadline_at>NOW(3)",
                json, claim.taskId(), claim.epoch(), claim.token()) == 1;
    }
    /**
     * PF-PROVENANCE-01 A: the gate the old comparison could never close. It is package-private so a
     * test can show that a job accepted under the previous rule is refused at publish time, which is
     * the expected consequence of bumping the version rather than a regression.
     */
    static void requireCurrentProtocol(Input input){
        if(!RULE.equals(input.ruleVersion())||!MODEL.equals(input.modelVersion())||!TOOL.equals(input.toolVersion())) {
            throw ApiError.conflict("REVIEW_PROTOCOL_STALE");
        }
    }
    /**
     * Worker delivery metadata: provider/model are request configuration, responseModel is separate,
     * and usage is the provider's own token counters from the frame's top level (absent when the
     * attempt did not reach the provider or any message lacked counters).
     */
    record Observed(String provider,String model,int modelCalls,String responseModel,JsonNode usage) {
        Observed(String provider,String model,int modelCalls){this(provider,model,modelCalls,"unrecorded",null);}
        Observed(String provider,String model,int modelCalls,String responseModel){this(provider,model,modelCalls,responseModel,null);}
    }
    record DraftContext(List<Map<String,Object>> segments,JsonNode groups,Set<String> served,Observed observed) {}
    private record NormalizedRefs(ArrayNode refs,int dropped,List<String> reasons) {}
    JsonNode validateDraft(Input input,JsonNode draft,DraftContext context) {
        List<Map<String,Object>> segments=context.segments();
        if(!draft.isObject())throw new IllegalStateException("review draft is not an object");
        if(!only(draft,Set.of("source_id","source_revision","outline_revision","questions","unassigned_refs"))||
                !input.sourceId().equals(draft.path("source_id").asText())||!safeInteger(draft.path("source_revision"))||
                draft.path("source_revision").asLong()!=input.revision()||!safeInteger(draft.path("outline_revision"))||
                draft.path("outline_revision").asLong()!=input.outlineRevision()||!draft.path("unassigned_refs").isArray()) {
            throw new IllegalStateException("review draft source or structure invalid");
        }
        JsonNode questions=draft.path("questions");
        if(!questions.isArray())throw new IllegalStateException("review draft questions missing");
        // PF-STABLE-01 B: zero questions is a named structural failure, never an empty success.
        if(questions.isEmpty())throw new IllegalStateException("EMPTY_QUESTIONS");
        if(questions.size()>segments.size())throw new IllegalStateException("review draft questions exceed segments");
        // PF-CONSISTENCY-01 B: a publishable review always has an outline. Without one the question
        // boundaries and the status would come from the model's own draft, which is the uncertainty
        // this batch removes. `accept` refuses such a job; reaching here without groups is a bug.
        JsonNode groups=context.groups();
        if(groups==null)throw new IllegalStateException("OUTLINE_REQUIRED review draft needs an outline");
        if(!groups.isArray())throw new IllegalStateException("review outline groups invalid");
        // PF-STABLE-01 C: the outline owns the question boundaries; the model may not re-split them.
        if(questions.size()!=groups.size()) {
            throw new IllegalStateException("QUESTION_COUNT_MISMATCH "+questions.size()+"!="+groups.size());
        }
        Map<String,Map<String,Object>> original=new HashMap<>();for(var segment:segments)original.put((String)segment.get("id"),segment);
        Map<String,Map<String,Object>> materialById=new HashMap<>();
        if(!input.selection().materials().isEmpty()) {
            for(var material:materials.authorized(input.owner(),input.mediaId(),input.selection())) {
                materialById.put((String)material.get("material_id"),material);
            }
        }
        Set<String> used=new HashSet<>(),questionIds=new HashSet<>(),priorQuestions=new HashSet<>();
        // PF-MR2-05 B (D21): the practice drafts bound to this job, by question id.
        Map<String,Long> draftRevisions=new HashMap<>();
        for(var saved:input.answers())draftRevisions.put(saved.question_id(),saved.revision());
        // PF-EVIDENCE-01 D: an empty served set cannot tell "not served" from "history lost".
        if(context.served().isEmpty()&&hasReferences(draft))throw new IllegalStateException("SERVED_SET_LOST");
        var validatedQuestions=mapper.createArrayNode();var degradations=mapper.createArrayNode();int refsDropped=0,pointsDropped=0;
        for(int index=0;index<questions.size();index++) {
            JsonNode question=questions.get(index);
            String id=question.path("id").asText();
            if(!only(question,Set.of("id","parent_id","question_refs","answer_refs","covered_points","gaps","advice","reason","material_background","practice_card","revised_answer","practice_feedback","quality_diagnosis"))) {
                throw new IllegalStateException("review draft question has unexpected fields");
            }
            if(!id.matches("[A-Za-z0-9_-]{1,64}")||!questionIds.add(id))throw new IllegalStateException("review draft question id invalid");
            if(!question.path("question_refs").isArray()||!question.path("answer_refs").isArray())throw new IllegalStateException("review draft question refs invalid");
            if(!contract.coveredPoints(question.path("covered_points"))||!shortStrings(question.path("gaps"),"gaps"))throw new IllegalStateException("review draft question lists invalid");
            // PF-CONSISTENCY-01 A: an empty advice or reason is a legal answer ("nothing to suggest
            // here"), and the cap is the one written in the shared contract, not a local 500.
            if(!contract.text(question.path("advice"),"advice")||!contract.text(question.path("reason"),"reason"))throw new IllegalStateException("review draft question text invalid");
            Set<String> allowedQuestions=segmentIds(groups.get(index).path("question_ids"));
            for(JsonNode ref:question.path("question_refs")) {
                String segmentId=ref.isObject()&&ref.path("segment_id").isTextual()?ref.path("segment_id").asText():null;
                if(segmentId==null||!allowedQuestions.contains(segmentId)) {
                    log.warn("review_draft_rejected failure_code={} field={} question_index={} group_index={}",
                            "QUESTION_OUTLINE_MISMATCH","questions[].question_refs",index,index);
                    throw new IllegalStateException("QUESTION_OUTLINE_MISMATCH");
                }
            }
            Set<String> allowedAnswers=segmentIds(groups.get(index).path("answer_ids"));
            // PF-STABLE-01 A/B: references are ids only; the server backfills and drops bad ones.
            // PF-MR2-06 A-1: the same accepted roles as the saved boundary (outline-roles.json).
            NormalizedRefs questionRefs=normalizeRefs(question.path("question_refs"),original,used,contract.outlineRoles().question(),allowedQuestions,context.served());
            NormalizedRefs answerRefs=normalizeRefs(question.path("answer_refs"),original,used,contract.outlineRoles().answer(),allowedAnswers,context.served());
            refsDropped+=questionRefs.dropped()+answerRefs.dropped();
            List<String> downgrades=new ArrayList<>(questionRefs.reasons());downgrades.addAll(answerRefs.reasons());
            boolean noQuestionRefs=questionRefs.refs().isEmpty(),noAnswerRefs=answerRefs.refs().isEmpty();
            // PF-CONSISTENCY-01 B: the outline group is the authority; there is no outline-less path.
            JsonNode group=groups.get(index);
            String status=AnswerStatus.derive(group,original);
            // PF-STATUS-01 A: an uncited question or answer is a draft diagnostic, not something
            // the report degraded, so it no longer appears in the degradation list.
            // PF-MR2-06 A-4: the server says why, whether or not the model cited the 待确认 segment. The
            // retired unknown_role_in_question stays registered only so older reports still render.
            if(AnswerStatus.UNCERTAIN.equals(status)&&!downgrades.contains("unknown_role_in_group"))downgrades.add("unknown_role_in_group");
            JsonNode coveredPoints=question.path("covered_points");
            // PF-STATUS-01 A: role ambiguity voids coverage, because we cannot attribute the quote.
            if(AnswerStatus.UNCERTAIN.equals(status)&&!coveredPoints.isEmpty()) {
                coveredPoints=mapper.createArrayNode();if(!downgrades.contains("uncertain_coverage_dropped"))downgrades.add("uncertain_coverage_dropped");
            }
            if((noQuestionRefs||noAnswerRefs)&&!coveredPoints.isEmpty()) {
                coveredPoints=mapper.createArrayNode();if(!downgrades.contains("coverage_without_refs"))downgrades.add("coverage_without_refs");
            }
            // PF-EVIDENCE-01 A: every surviving point must quote the answer, materials or not.
            var groundedPoints=mapper.createArrayNode();int droppedPoints=0;
            for(JsonNode point:coveredPoints) {
                if(groundedPoint(point,answerRefs.refs()))groundedPoints.add(point);
                else {
                    droppedPoints++;
                    if(!downgrades.contains("coverage_ungrounded"))downgrades.add("coverage_ungrounded");
                }
            }
            pointsDropped+=droppedPoints;coveredPoints=groundedPoints;
            // PF-STATUS-01 A: coverage no longer decides the status. When every point was
            // ungrounded the empty list is still reported, because the user needs to know why.
            if(coveredPoints.isEmpty()&&droppedPoints>0&&!downgrades.contains("no_grounded_coverage"))downgrades.add("no_grounded_coverage");
            JsonNode parent=question.path("parent_id");
            boolean outlineParent = parent.isTextual() && parent.equals(group.path("parent_id"));
            if(!parent.isMissingNode()&&!parent.isNull()&&!outlineParent&&(!parent.isTextual()||!priorQuestions.contains(parent.asText()))) {
                throw new IllegalStateException("review draft follow-up parent invalid");
            }
            JsonNode background=question.path("material_background");
            // PF-MR2-05 A: structure still voids the draft; content that does not match the selected
            // material drops only that citation, the same way a bad transcript reference is dropped.
            ArrayNode keptBackground=mapper.createArrayNode();
            if(!background.isMissingNode()){
                if(!background.isArray()||background.size()>contract.maxItems("material_background"))throw new IllegalStateException("review draft material structure invalid");
                for(JsonNode ref:background){
                    if(!ref.isObject()||!only(ref,Set.of("material_id","revision","sha256","quote"))||
                            !ref.path("material_id").isTextual()||ref.path("material_id").asText().isBlank()||
                            !safeInteger(ref.path("revision"))||
                            !ref.path("sha256").isTextual()||ref.path("sha256").asText().isBlank()||
                            !contract.requiredText(ref.path("quote"),"material_quote")) {
                        throw new IllegalStateException("review draft material citation invalid");
                    }
                    var material=materialById.get(ref.path("material_id").asText());
                    if(material==null||ref.path("revision").asLong()!=((Number)material.get("revision")).longValue()||
                            !ref.path("sha256").asText().equals(material.get("sha256"))) {
                        if(!downgrades.contains("material_ref_invalid"))downgrades.add("material_ref_invalid");
                        continue;
                    }
                    if(!groundedInMaterial(ref.path("quote").asText(),(String)material.get("text"))) {
                        if(!downgrades.contains("material_quote_ungrounded"))downgrades.add("material_quote_ungrounded");
                        continue;
                    }
                    keptBackground.add(ref);
                }
            }
            if(!materialById.isEmpty()&&keptBackground.isEmpty()) {
                downgrades.add("MATERIAL_NONE_CITED");
            }
            JsonNode card=question.path("practice_card"),answer=question.path("revised_answer");
            boolean practiceSuggestionAvailable=false;
            if(!card.isMissingNode()&&!contract.practiceCard(card))throw new IllegalStateException("review draft practice structure invalid");
            if(!answer.isMissingNode()&&!contract.text(answer,"revised_answer"))throw new IllegalStateException("review draft revised answer invalid");
            JsonNode feedback=question.path("practice_feedback");
            if(!feedback.isMissingNode()&&!contract.practiceFeedback(feedback))throw new IllegalStateException("review draft practice feedback structure invalid");
            boolean internalReference=PracticeCardRules.internalReferenceInText(question);
            boolean fieldLabel=PracticeCardRules.fieldLabelInText(question);
            ObjectNode safe=question.deepCopy();
            safe.set("question_refs",questionRefs.refs());safe.set("answer_refs",answerRefs.refs());safe.put("status",status);
            safe.set("covered_points",coveredPoints);
            JsonNode diagnosis=question.path("quality_diagnosis");
            if(!diagnosis.isMissingNode()) {
                if(contract.qualityDiagnosis(diagnosis)) {
                    ObjectNode tagged=diagnosis.deepCopy();
                    tagged.put("ai_label","AI_SUGGESTION");
                    tagged.put("disclaimer","AI 诊断建议仅供参考，不代表客观事实或录音评分");
                    safe.set("quality_diagnosis",tagged);
                } else {
                    safe.remove("quality_diagnosis");
                    if(!downgrades.contains("quality_diagnosis_invalid"))downgrades.add("quality_diagnosis_invalid");
                }
            }
            safe.set("material_background",keptBackground);
            if(answer.isMissingNode())safe.put("revised_answer","");
            if(internalReference)downgrades.add(PracticeCardRules.INTERNAL_REFERENCE_IN_TEXT);
            if(fieldLabel)downgrades.add(PracticeCardRules.FIELD_LABEL_IN_TEXT);
            if((internalReference&&PracticeCardRules.containsInternalReference(question.path("advice").asText()))||
                    (fieldLabel&&PracticeCardRules.containsFieldLabel(question.path("advice").asText()))) {
                safe.put("advice","本题准备建议含生成格式文字，已隐藏；请回听原题核对。");
            }
            var spoken=mapper.createArrayNode();for(JsonNode ref:answerRefs.refs()){
                ObjectNode tagged=ref.deepCopy();tagged.put("source_kind","spoken_quote");spoken.add(tagged);
            }
            safe.set("spoken_quote",spoken);safe.put("revised_answer_status","needs_verification");
            if(card.isMissingNode()){
                ObjectNode fallback=mapper.createObjectNode();fallback.put("goal","核对题目和原回答");fallback.put("evidence_gap","未选择背景材料，知识事实待核查");
                fallback.put("next_step","根据有证据的原回答练习表达");fallback.set("to_verify",mapper.createArrayNode());
                fallback.put("follow_up","请核查本题事实依据");fallback.put("reference_answer","参考表达待核查");safe.set("practice_card",fallback);
                safe.put("revised_answer","");safe.set("material_background",mapper.createArrayNode());
            } else {
                String practiceProblem=fieldLabel?PracticeCardRules.FIELD_LABEL_IN_TEXT:
                        internalReference?PracticeCardRules.INTERNAL_REFERENCE_IN_TEXT:
                        AnswerStatus.NO_ANSWER.equals(status)?PracticeCardRules.NO_ANSWER_NO_PRACTICE:
                        PracticeCardRules.problem(card,questionRefs.refs(),question.path("gaps")).orElse(null);
                if(practiceProblem!=null) {
                    if(!downgrades.contains(practiceProblem))downgrades.add(practiceProblem);
                    safe.set("practice_card",PracticeCardRules.placeholder(mapper,card,practiceProblem));
                    safe.put("revised_answer","");
                } else practiceSuggestionAvailable=true;
            }
            // PF-MR2-05 B (D21): keep the comparison only when it fits the bound draft and this question's
            // gaps; otherwise only this question loses it, with the reason. It is never evidence.
            var feedbackOutcome=PracticeCardRules.feedbackOutcome(feedback,question.path("gaps"),draftRevisions.get(id),status);
            if(feedbackOutcome.keep())safe.set("practice_feedback",feedback.deepCopy());else safe.remove("practice_feedback");
            if(feedbackOutcome.reason()!=null&&!downgrades.contains(feedbackOutcome.reason()))downgrades.add(feedbackOutcome.reason());
            ObjectNode suggestion=mapper.createObjectNode();suggestion.put("source_kind","practice_suggestion");
            suggestion.put("available",practiceSuggestionAvailable);
            suggestion.set("card",safe.path("practice_card"));suggestion.set("revised_answer",safe.path("revised_answer"));
            suggestion.put("verification_status","needs_verification");safe.set("practice_suggestion",suggestion);
            if(!downgrades.isEmpty()) {
                ObjectNode note=mapper.createObjectNode();note.put("question_id",id);note.put("status",status);
                note.put("dropped_question_refs",questionRefs.dropped());note.put("dropped_answer_refs",answerRefs.dropped());
                note.put("dropped_points",droppedPoints);note.set("reasons",mapper.valueToTree(downgrades));degradations.add(note);
            }
            validatedQuestions.add(safe);
            priorQuestions.add(id);
        }
        NormalizedRefs unassigned=normalizeRefs(draft.path("unassigned_refs"),original,used,null,null,context.served());
        refsDropped+=unassigned.dropped();
        if(unassigned.dropped()>0) {
            ObjectNode note=mapper.createObjectNode();note.put("question_id","unassigned");note.put("status","");
            note.put("dropped_question_refs",unassigned.dropped());note.put("dropped_answer_refs",0);
            note.set("reasons",mapper.valueToTree(unassigned.reasons()));degradations.add(note);
        }
        // PF-STABLE-01 B: content gaps are reported, not fatal; A single malformed quote must not void a review.
        int uncovered=original.size()-used.size();
        ObjectNode report=mapper.createObjectNode();report.put("source_id",input.sourceId());report.put("source_revision",input.revision());
        report.put("source_sha256",input.hash());report.put("speaker_revision",input.speakerRevision());
        report.put("outline_revision",input.outlineRevision());report.put("outline_sha256",input.outlineHash());
        Observed observed=context.observed();
        // Status provenance remains a fact about server rules, independent of media/model provenance.
        report.put("rule_version",RULE);report.put("model_version",MODEL);report.put("tool_version",TOOL);
        report.put("synthetic_model",syntheticModel());report.put("status_source","server_rule");
        report.put("model_calls",observed.modelCalls());
        ReviewProvenance.attach(mapper,report,input,observed,mapper.createObjectNode());
        report.put("materials_selected",input.selection().materials().size());
        report.put("selection_revision",input.selection().revision());
        report.put("refs_dropped",refsDropped);report.put("points_dropped",pointsDropped);
        report.put("uncovered_segments",uncovered);report.set("degradations",degradations);
        var materialSummary=new ArrayList<Map<String,Object>>();for(var item:input.selection().materials()){
            var detail=materialById.get(item.get("material_id"));
            materialSummary.add(Map.of("material_id",item.get("material_id"),"revision",item.get("revision"),"sha256",item.get("sha256"),
                    "name",detail.get("name"),"kind",detail.get("kind")));
        }
        report.set("materials",mapper.valueToTree(materialSummary));
        report.set("practice_input",mapper.valueToTree(input.answers()));report.put("generated_at",Instant.now().toString());
        report.set("questions",validatedQuestions);report.set("unassigned_refs",unassigned.refs());return report;
    }
    /** Bound revision metadata only. Missing adapter identity remains unrecorded, including historical ASR rows. */
    JsonNode transcriptMetadata(Input input) {
        return reportViewSupport.transcriptMetadata(input);
    }
    /**
     * PF-STABLE-01 A/B: a reference carries only a segment id. Each id is resolved against the
     * revision, the pages this attempt actually served, the expected role and the outline group;
     * anything that fails is dropped and counted instead of voiding the whole draft.
     */
    private NormalizedRefs normalizeRefs(JsonNode refs,Map<String,Map<String,Object>> original,Set<String> used,Set<String> roles,
            Set<String> allowed,Set<String> served) {
        ArrayNode kept=mapper.createArrayNode();int dropped=0;List<String> reasons=new ArrayList<>();
        if(!refs.isArray())return new NormalizedRefs(kept,0,reasons);
        for(JsonNode ref:refs) {
            String reason=null,id=null;Map<String,Object> source=null;
            if(!ref.isObject())reason="reference_not_object";
            else {
                JsonNode raw=ref.path("segment_id");
                if(!raw.isTextual()||raw.asText().isBlank())reason="segment_id_missing";
                else {
                    id=raw.asText();source=original.get(id);
                    if(source==null) {
                        reason="segment_unknown";
                    } else if(!served.contains(id)) {
                        reason="segment_not_served";
                    } else if(roles!=null&&!accepts(roles,(String)source.get("role"))) {
                        reason="role_mismatch";
                    } else if(allowed!=null&&!allowed.contains(id)) {
                        reason="group_mismatch";
                    } else if(!used.add(id)) {
                        reason="duplicate_reference";
                    }
                }
            }
            if(reason!=null) {dropped++;if(!reasons.contains(reason))reasons.add(reason);continue;}
            ObjectNode full=mapper.createObjectNode();full.put("segment_id",id);
            full.put("start_ms",((Number)source.get("start_ms")).longValue());
            full.put("end_ms",((Number)source.get("end_ms")).longValue());
            full.put("text",(String)source.get("text"));
            // PF-MR2-07 A: the only place a reference's role is computed. The page and the export read
            // this field; neither looks the transcript up again.
            full.put("role",(String)source.get("role"));kept.add(full);
        }
        return new NormalizedRefs(kept,dropped,reasons);
    }
    /** PF-EVIDENCE-01 A: the quote anchor is compared after removing whitespace and punctuation. */
    private static boolean groundedInAnswer(String claim,JsonNode answerRefs) {
        String body=null;
        if(claim.startsWith("原回答提及：")) {
            body=claim.substring("原回答提及：".length());
        } else if(claim.startsWith("原回答提及:")) {
            body=claim.substring("原回答提及:".length());
        }
        if(body==null)return false;
        String needle=withoutPunctuation(body);
        if(needle.isEmpty())return false;
        for(JsonNode ref:answerRefs) {
            if(withoutPunctuation(ref.path("text").asText()).contains(needle))return true;
        }
        return false;
    }
    private static boolean groundedPoint(JsonNode point,JsonNode answerRefs) {
        if(point.isTextual())return groundedInAnswer(point.asText(),answerRefs);
        if(!point.isObject()||!point.path("segment_id").isTextual()||!point.path("quote").isTextual())return false;
        String id=point.path("segment_id").asText();
        String quote=withoutPunctuation(point.path("quote").asText());
        if(quote.isEmpty())return false;
        for(JsonNode ref:answerRefs) {
            if(id.equals(ref.path("segment_id").asText())&&withoutPunctuation(ref.path("text").asText()).contains(quote))return true;
        }
        return false;
    }
    private static String withoutPunctuation(String value) {return value.replaceAll("[\\s\\p{P}\\p{Z}]+","");}
    /**
     * PF-MR2-05 A: a material quote is grounded when it is a substring of the material text, or
     * when it is one after both sides lose whitespace and punctuation. PDF/DOCX text keeps line
     * breaks and runs of spaces that a model naturally collapses; that is not a forged quote.
     */
    static boolean groundedInMaterial(String quote,String text) {
        if(text==null||quote==null)return false;
        if(text.contains(quote))return true;
        String needle=withoutPunctuation(quote);
        return !needle.isEmpty()&&withoutPunctuation(text).contains(needle);
    }
    private static boolean hasReferences(JsonNode draft) {
        for(JsonNode question:draft.path("questions")) {
            if(question.path("question_refs").size()>0||question.path("answer_refs").size()>0)return true;
        }
        return draft.path("unassigned_refs").size()>0;
    }
    private static Set<String> segmentIds(JsonNode values) {
        Set<String> ids=new HashSet<>();
        if(values!=null&&values.isArray()) {
            for(JsonNode item:values) {
                if(item.isTextual()) {
                    ids.add(item.asText());
                }
            }
        }
        return ids;
    }
    private static boolean safeInteger(JsonNode value){return value.isIntegralNumber()&&value.canConvertToLong()&&
            value.asLong()>=0&&value.asLong()<=9_007_199_254_740_991L;}
    private static boolean only(JsonNode value,Set<String> allowed){if(!value.isObject())return false;
        var names=value.fieldNames();
        while(names.hasNext()) {
            if(!allowed.contains(names.next())) {return false;}
        }
        return true;}
    /** PF-CONSISTENCY-01 A: the caps come from the shared contract, so the field name travels with the check. */
    private boolean shortStrings(JsonNode values,String field){return contract.shortList(values,field);}
    /**
     * PF-CONFIRM-02 C: {@code transcript_revision} keeps its meaning (the current transcript revision).
     * {@code bound_transcript_revision} is the revision this outline was saved against, 0 without an
     * outline, so the page can show a stale boundary before {@code OUTLINE_STALE_RESET_REQUIRED} does.
     */
    Map<String,Object> outline(long owner,String mediaId) {
        var row=current(owner,mediaId,false);String source=(String)row.get("source_id");
        long revision=((Number)row.get("outline_revision")).longValue();
        return Map.of("source_id",source,"revision",revision,"transcript_revision",((Number)row.get("current_revision")).longValue(),
                "bound_transcript_revision",revision==0?0L:boundTranscriptRevision(source,revision),
                "groups",revision==0?mapper.createArrayNode():outlineContent(source,revision).path("groups"));
    }
    Map<String,Object> draftOutline(long owner,String mediaId,DraftOutlineService proposer) {
        var row=current(owner,mediaId,false);String source=(String)row.get("source_id");
        long transcript=((Number)row.get("current_revision")).longValue();
        var preview=proposer.preview(segments(source,transcript));
        return Map.of("source_id",source,"transcript_revision",transcript,"auto_suggested",true,
                "confidence_label","AUTO_PRELABEL","segments",preview.segments(),"groups",preview.groups());
    }
    Map<String,Object> autoConfirmDraftOutline(long owner,String mediaId,DraftOutlineService proposer) {
        return autoConfirmDraftOutline(owner,mediaId,proposer,false,null);
    }
    Map<String,Object> autoConfirmDraftOutline(long owner,String mediaId,DraftOutlineService proposer,boolean saveUnknown,
            @Nullable TranscriptService transcriptService) {
        var row=current(owner,mediaId,false);String source=(String)row.get("source_id");
        long transcript=((Number)row.get("current_revision")).longValue();
        var preview=proposer.preview(segments(source,transcript));
        if(saveUnknown&&transcriptService!=null) {
            List<TranscriptService.Segment> revised=new ArrayList<>();
            boolean changed=false;
            for(Map<String,Object> segment:preview.segments()) {
                String role=String.valueOf(segment.get("role"));
                String suggested=String.valueOf(segment.get("suggested_role"));
                if("UNKNOWN".equals(role)&&!"UNKNOWN".equals(suggested)) { role=suggested; changed=true; }
                Object speaker=segment.get("speaker_id");
                if(speaker==null||!String.valueOf(speaker).matches("[A-Za-z0-9_-]{1,64}")) continue;
                revised.add(new TranscriptService.Segment(String.valueOf(segment.get("id")),
                        ((Number)segment.get("start_ms")).longValue(),((Number)segment.get("end_ms")).longValue(),
                        String.valueOf(segment.get("text")),String.valueOf(speaker),role,
                        ((Number)segment.getOrDefault("track",0)).intValue(),
                        segment.get("confidence") instanceof Number value?value.doubleValue():null));
            }
            if(changed&&revised.size()==preview.segments().size()) {
                transcriptService.revise(owner,mediaId,new TranscriptService.Revision(transcript,revised));
                row=current(owner,mediaId,false); transcript=((Number)row.get("current_revision")).longValue();
                preview=proposer.preview(segments(source,transcript));
            }
        }
        if(preview.groups().isEmpty())throw ApiError.bad("DRAFT_OUTLINE_EMPTY");
        ObjectNode body=mapper.createObjectNode();body.put("expected_revision",((Number)row.get("outline_revision")).longValue());
        body.put("transcript_revision",transcript);body.set("groups",mapper.valueToTree(preview.groups()));
        return reviseOutline(owner,mediaId,body);
    }
    private long boundTranscriptRevision(String source,long revision) {
        var rows=db.queryForList("SELECT transcript_revision FROM pf_review_outline_revision WHERE source_id=? AND revision=?",source,revision);
        if(rows.size()!=1)throw ApiError.missing();
        return ((Number)rows.getFirst().get("transcript_revision")).longValue();
    }
    Map<String,Object> reviseOutline(long owner,String mediaId,JsonNode body) {
        if(body==null||!body.path("expected_revision").isIntegralNumber()||!body.path("transcript_revision").isIntegralNumber()||
                !body.path("groups").isArray()||body.path("groups").size()>500)throw ApiError.bad("invalid outline revision");
        try{return tx.execute(state->{
            var row=current(owner,mediaId,true);String source=(String)row.get("source_id");
            long current=((Number)row.get("outline_revision")).longValue(),transcript=((Number)row.get("current_revision")).longValue();
            if(current!=body.path("expected_revision").asLong()||transcript!=body.path("transcript_revision").asLong()) {
                throw ApiError.conflict("OUTLINE_REVISION_CONFLICT");
            }
            var segments=segments(source,transcript);Map<String,String> roles=new HashMap<>();for(var s:segments)roles.put((String)s.get("id"),(String)s.get("role"));
            validateOutlineGroups(body.path("groups"),roles);
            ObjectNode content=mapper.createObjectNode();content.set("groups",body.path("groups"));
            String json;try{json=mapper.writeValueAsString(content);}catch(Exception error){throw new IllegalStateException(error);}
            if(current==0)db.update("INSERT INTO pf_review_outline(source_id,current_revision) VALUES(?,0)",source);
            db.update("INSERT INTO pf_review_outline_revision(source_id,revision,transcript_revision,content_sha256,content_json) VALUES(?,?,?,?,?)",
                    source,current+1,transcript,sha(json),json);
            if(db.update("UPDATE pf_review_outline SET current_revision=? WHERE source_id=? AND current_revision=?",current+1,source,current)!=1) {
                throw ApiError.conflict("OUTLINE_REVISION_CONFLICT");
            }
            return Map.of("source_id",source,"revision",current+1,"transcript_revision",transcript,"groups",body.path("groups"));
        });}catch(DuplicateKeyException error){throw ApiError.conflict("OUTLINE_REVISION_CONFLICT");}
    }
    /**
     * The boundary a user saves: ordered groups, a question in every group, each segment at most once,
     * and every position holding a role it accepts. Package-private so the shared outline role cases
     * (packages/contracts/outline-role-cases.json) run against the same check the endpoint uses.
     */
    void validateOutlineGroups(JsonNode groups,Map<String,String> roles) {
        // PF-MR2-06 A-1: question = 面试官 or 待确认, answer = 我 or 待确认, read from outline-roles.json.
        var accepted=contract.outlineRoles();
        Set<String> ids=new HashSet<>(),groupIds=new HashSet<>();
        for(JsonNode group:groups){
            String id=group.path("id").asText();
            JsonNode parent=group.path("parent_id");
            if(!parent.isMissingNode()&&!parent.isNull()&&(!parent.isTextual()||!groupIds.contains(parent.asText()))) {
                throw ApiError.bad("invalid follow-up parent");
            }
            if(!id.matches("[A-Za-z0-9_-]{1,64}")||!groupIds.add(id)||!group.path("question_ids").isArray()||
                    group.path("question_ids").isEmpty()||!group.path("answer_ids").isArray())throw ApiError.bad("invalid outline group");
            for(JsonNode item:group.path("question_ids")) {
                if(!item.isTextual()||!accepts(accepted.question(),roles.get(item.asText()))||!ids.add(item.asText())) {throw ApiError.bad("invalid question assignment");}
            }
            for(JsonNode item:group.path("answer_ids")) {
                if(!item.isTextual()||!accepts(accepted.answer(),roles.get(item.asText()))||!ids.add(item.asText())) {throw ApiError.bad("invalid answer assignment");}
            }
        }
    }
    /** An id missing from the transcript has no role; immutable sets reject a null lookup, so guard it. */
    private static boolean accepts(Set<String> roles,String role) {return role!=null&&roles.contains(role);}
    /**
     * PF-CONSISTENCY-01 B: the outline gate sits on the two user-facing entry points that call this
     * method — {@code accept} (create the job) and {@code authorized} (the model reads the
     * transcript). Rejecting here is early enough that nobody waits three minutes to hear that the
     * boundary is missing, and it cannot be bypassed by calling {@code publish} directly.
     */
    private void requireCompatibleOutline(String source,long outline,long transcript) {
        if(outline==0)throw ApiError.conflict("OUTLINE_REQUIRED 请先确认题目边界再生成复盘");
        var rows=db.queryForList("SELECT transcript_revision FROM pf_review_outline_revision WHERE source_id=? AND revision=?",source,outline);
        if(rows.size()!=1||((Number)rows.getFirst().get("transcript_revision")).longValue()!=transcript) {
            throw ApiError.conflict("OUTLINE_STALE_RESET_REQUIRED");
        }
    }
    List<Map<String,Object>> reports(long owner,String mediaId) {
        var latest=current(owner,mediaId,false);String source=(String)latest.get("source_id");
        long revision=((Number)latest.get("current_revision")).longValue(),outline=((Number)latest.get("outline_revision")).longValue();
        // Pull all review input snapshot columns in ONE query and cache current materials/practice lookups
        // so listing up to 100 reports runs in O(1) DB queries instead of 400-800 N+1 queries.
        record RawReport(String taskId,String status,String failureCode,long sourceRevision,String sourceSha,
                long speakerRevision,long outlineRevision,String outlineSha,long selectionRevision,String materialsJson,
                String practiceJson,String ruleVersion,String modelVersion,String toolVersion,long mediaVersion,
                Object resultCreatedAt) {}
        List<RawReport> raw=db.query(
                "SELECT j.id,j.status,j.failure_code,i.source_revision,i.source_sha256,i.speaker_revision,"
                        + "i.outline_revision,i.outline_sha256,i.selection_revision,i.materials_json,i.practice_json,"
                        + "i.rule_version,i.model_version,i.tool_version,j.media_version,r.created_at AS result_created_at "
                        + "FROM pf_job j JOIN pf_review_input i ON i.job_id=j.id "
                        + "LEFT JOIN pf_review_result r ON r.job_id=j.id "
                        + "WHERE j.owner_id=? AND j.media_id=? AND i.source_id=? ORDER BY j.created_at DESC LIMIT 100",
                (rs,n)->new RawReport(rs.getString(1),rs.getString(2),rs.getString(3),rs.getLong(4),rs.getString(5),
                        rs.getLong(6),rs.getLong(7),rs.getString(8),rs.getLong(9),rs.getString(10),
                        rs.getString(11),rs.getString(12),rs.getString(13),rs.getString(14),rs.getLong(15),
                        rs.getObject("result_created_at")),
                owner,mediaId,source);
        if(raw.isEmpty())return List.of();
        MaterialService.Selection currentSelection=materials.selection(owner,mediaId,false);
        Map<String,Boolean> materialMatchCache=new java.util.HashMap<>();
        Map<String,List<PracticeService.Answer>> practiceCache=new java.util.HashMap<>();
        List<Map<String,Object>> out=new ArrayList<>(raw.size());
        for(var item:raw) {
            Map<String,Object> result=new LinkedHashMap<>();result.put("task_id",item.taskId());result.put("status",item.status());
            result.put("failure_code",item.failureCode());result.put("source_revision",item.sourceRevision());result.put("outline_revision",item.outlineRevision());
            Input snapshot;
            try{
                snapshot=new Input(item.taskId(),source,item.sourceRevision(),item.sourceSha(),item.speakerRevision(),
                        item.outlineRevision(),item.outlineSha(),mediaId,item.mediaVersion(),owner,
                        new MaterialService.Selection(item.selectionRevision(),parseMaterials(item.materialsJson())),
                        mapper.readValue(item.practiceJson(),new TypeReference<List<PracticeService.Answer>>(){}),
                        item.ruleVersion(),item.modelVersion(),item.toolVersion());
            }catch(Exception error){throw new IllegalStateException("stored review snapshot invalid",error);}
            boolean revisionsMatch = item.sourceRevision() == revision && item.outlineRevision() == outline;
            boolean matMatches = true;
            if (revisionsMatch) {
                String matKey = item.selectionRevision() + "|" + item.materialsJson();
                matMatches = materialMatchCache.computeIfAbsent(matKey, k ->
                        currentSelection.revision() == snapshot.selection().revision()
                                && currentSelection.materials().equals(snapshot.selection().materials())
                                && materials.matches(owner, mediaId, snapshot.selection()));
            }
            boolean sourceStale = stale(item.sourceRevision(), item.outlineRevision(), revision, outline, !matMatches);
            String pracKey = item.sourceRevision() + "|" + item.outlineRevision();
            List<PracticeService.Answer> currentAnswers = practiceCache.computeIfAbsent(pracKey,
                    k -> practice.snapshot(owner, mediaId, item.sourceRevision(), item.outlineRevision(), false));
            boolean practiceStale = !currentAnswers.equals(snapshot.answers());
            result.put("stale", sourceStale || practiceStale);
            result.put("source_stale", sourceStale);
            result.put("practice_stale", practiceStale);
            result.put("practice_editable", "SUCCEEDED".equals(item.status()) && !sourceStale);
            // PF-PROVENANCE-01 C: a protocol change is a label, never a red mark.
            result.put("generated_by",generatedBy(snapshot));result.put("created_at",resultCreatedAt(item.resultCreatedAt()));
            out.add(result);
        }
        return out;
    }
    Map<String,Object> report(long owner,String mediaId,String taskId) {
        var latest=current(owner,mediaId,false);var rows=db.queryForList("SELECT j.status,j.failure_code,j.result_json,i.source_revision,i.outline_revision,rr.attempt_id,j.created_at AS task_created_at,rr.created_at AS result_created_at FROM pf_job j JOIN pf_review_input i ON i.job_id=j.id LEFT JOIN pf_review_result rr ON rr.job_id=j.id WHERE j.id=? AND j.owner_id=? AND j.media_id=? AND i.source_id=?",taskId,owner,mediaId,latest.get("source_id"));
        if(rows.size()!=1)throw ApiError.missing();var row=rows.getFirst();
        Map<String,Object> result=new LinkedHashMap<>();result.put("task_id",taskId);result.put("status",row.get("status"));
        Input snapshot=input(taskId);
        boolean sourceStale=stale(((Number)row.get("source_revision")).longValue(),((Number)row.get("outline_revision")).longValue(),
                ((Number)latest.get("current_revision")).longValue(),((Number)latest.get("outline_revision")).longValue(),
                !materials.matches(snapshot.owner(),snapshot.mediaId(),snapshot.selection()));
        boolean practiceStale=!practice.matches(snapshot.owner(),snapshot.mediaId(),snapshot.revision(),snapshot.outlineRevision(),snapshot.answers(),false);
        result.put("stale",sourceStale||practiceStale);
        result.put("source_stale",sourceStale);
        result.put("practice_stale",practiceStale);
        result.put("practice_editable","SUCCEEDED".equals(row.get("status"))&&!sourceStale);
        result.put("generated_by",generatedBy(snapshot));
        result.put("created_at",resultCreatedAt(row.get("result_created_at")));
        if(row.get("failure_code")!=null)result.put("failure_code",row.get("failure_code"));
        // PF-TRACE-01 C: the review page links to this attempt's read-only trace.
        if(row.get("attempt_id")!=null)result.put("attempt_id",row.get("attempt_id"));
        // PF-HARNESS-02 F: stage is derived from the existing job status and attempt row; no new
        // column, no new event, no SSE. An ACTIVE grant cannot be split into read vs generate
        // because the runtime persists neither tool calls nor model steps mid-run.
        String status=String.valueOf(row.get("status")),stage=null;Long stageStart=null;
        if("QUEUED".equals(status)){stage="starting";stageStart=DbClock.epochMillis(row.get("task_created_at"));}
        else if("RUNNING".equals(status)){
            var grants=db.queryForList("SELECT state,created_at FROM pf_agent_grant WHERE job_id=? ORDER BY created_at DESC LIMIT 1",taskId);
            if(grants.isEmpty()){stage="starting";stageStart=DbClock.epochMillis(row.get("task_created_at"));}
            else{stage="READY".equals(grants.getFirst().get("state"))?"verifying":"working";
                stageStart=DbClock.epochMillis(grants.getFirst().get("created_at"));}
        }
        if(stage!=null){result.put("stage",stage);result.put("stage_started_at_ms",stageStart);}
        if(row.get("result_json")!=null)try{
            ObjectNode report=(ObjectNode)mapper.readTree((String)row.get("result_json"));
            report.set("summary",mapper.valueToTree(ReviewSummary.of(report.path("questions"))));
            result.put("report",report);
        }
        catch(Exception error){throw new IllegalStateException(error);}return result;
    }
    /** Result-row write time, not enqueue/download time or the exact transaction commit instant. */
    private static String resultCreatedAt(Object value) {
        Long millis=DbClock.epochMillis(value);
        return millis==null?null:Instant.ofEpochMilli(millis).toString();
    }
    /**
     * PF-CONSISTENCY-01 C: turn the worker's {@code invalid_fields} into a names-and-counts string.
     *
     * <p>The worker sends {@code [{question, field, expected}]}. Only the question index and the
     * field name are read: `expected` and any other key are ignored, and a field name that is not a
     * short identifier becomes {@code unnamed} instead of being copied through. A misbehaving or
     * compromised sender therefore cannot put transcript text into the job diagnostic.
     *
     * @param fields the untrusted {@code validation.invalid_fields} node
     * @return e.g. {@code q1:advice,q1:reason (2)}, or empty when nothing was reported
     */
    static String invalidFieldSummary(JsonNode fields) {
        if(fields==null||!fields.isArray()||fields.isEmpty())return "";
        List<String> names=new ArrayList<>();
        for(JsonNode item:fields) {
            JsonNode field=item.path("field");
            String name=field.isTextual()&&field.asText().matches("[A-Za-z_]{1,32}(\\[\\])?")?field.asText():"unnamed";
            JsonNode question=item.path("question");
            names.add(question.isIntegralNumber()?"q"+question.asInt()+":"+name:name);
        }
        return String.join(",",names)+" ("+names.size()+")";
    }
    /** PF-PROMPT-01 B: the bridge reason becomes a user-visible failure code, never a generic one. */
    static String reviewFailureCode(String message) {
        return ReviewReportViewSupport.reviewFailureCode(message);
    }



    /**
     * PF-PROVENANCE-01 A: the protocol comparison the old `snapshotStale` inlined and that no test
     * could reach, because both sides read the same constants. It is now its own answer, and a
     * stored triple that differs from the constants makes it true.
     */
    static boolean protocolChanged(Input input){
        return !RULE.equals(input.ruleVersion())||!MODEL.equals(input.modelVersion())||!TOOL.equals(input.toolVersion());
    }

    /** The pure part of staleness: two revisions and whether the inputs moved. Versions cannot enter. */
    static boolean stale(long sourceRevision,long outlineRevision,long currentSource,long currentOutline,boolean inputsStale){
        return sourceRevision!=currentSource||outlineRevision!=currentOutline||inputsStale;
    }

    /** PF-PROVENANCE-01 C: which rules produced this report, and whether they are still the current ones. */
    static Map<String,Object> generatedBy(Input input){
        Map<String,Object> value=new LinkedHashMap<>();
        value.put("rule_version",input.ruleVersion());value.put("model_version",input.modelVersion());
        value.put("tool_version",input.toolVersion());value.put("current",!protocolChanged(input));
        return value;
    }
    /**
     * PF-JOURNEY-01 B2: the export is a contract made of named sections.
     *
     * <p>A StringBuilder that happens to be long loses a paragraph silently the day someone edits
     * it. The order lives in {@link #EXPORT_SECTIONS}, every section is required, and an unknown or
     * empty section fails the export instead of shipping a shorter file.
     */
    static final List<String> EXPORT_SECTIONS=List.of("origin","status_source","summary","status_note","meta","questions","footer");

    String export(long owner,String mediaId,String taskId) {
        var view=report(owner,mediaId,taskId);JsonNode result=(JsonNode)view.get("report");
        if(!"SUCCEEDED".equals(view.get("status"))||result==null)throw ApiError.conflict("report unavailable");
        return exportBody(mediaId,taskId,result,yes(view.get("stale")),view.get("generated_by"),contract.refRoleText());
    }

    /** The section list, independent of the database, so a test can render a report it built itself. */
    static String exportBody(String mediaId,String taskId,JsonNode result,boolean stale,Object generatedBy) {
        return exportBody(mediaId,taskId,result,stale,generatedBy,RefRoleText.defaults());
    }

    static String exportBody(String mediaId,String taskId,JsonNode result,boolean stale,Object generatedBy,RefRoleText roles) {
        Map<String,String> sections=new LinkedHashMap<>();
        // PF-PROVENANCE-01 B: origin and status source read the same report_json the page reads.
        sections.put("origin",provenanceLine(result));
        sections.put("status_source",statusSourceLine(result));
        // The read endpoint supplies this summary; export renders the very same object.
        // Direct exportBody callers (tests and import tools) may supply an unadorned report. The
        // HTTP export path always arrives through report(), so it uses that exact summary object.
        JsonNode summary=result.path("summary");
        if(summary.isMissingNode()){
            summary=new com.fasterxml.jackson.databind.ObjectMapper()
                    .valueToTree(ReviewSummary.of(result.path("questions")));
        }
        sections.put("summary",ReviewSummary.block(summary));
        sections.put("status_note",STATUS_NOTE);
        sections.put("meta",metaSection(mediaId,taskId,result,stale,generatedBy));
        sections.put("questions",questionsSection(result,roles));
        // PF-JOURNEY-01 B3: the footer is the report's own disclosure, so page and file cannot differ.
        sections.put("footer",disclosureLine(result));
        return assembleExport(sections);
    }

    /** PF-STATUS-01 D / PF-031: Track A status describes recording facts only; Track B AI suggestions are labeled AI_SUGGESTION. */
    private static final String STATUS_NOTE="状态说明：轨 A 作答状态仅描述录音中的事实作答情况，由服务端按转写与题界确定性派生；"
            + "轨 B 的 AI 质量诊断、追问教练与准备建议均标为 AI_SUGGESTION，供回听核对与练习参考，不代表客观事实或评分。";

    /**
     * PF-JOURNEY-01 B2: join the sections in the declared order, or refuse.
     *
     * @throws IllegalStateException when a required section is missing/blank, or an undeclared one appears
     */
    static String assembleExport(Map<String,String> sections) {
        List<String> unknown=sections.keySet().stream().filter(name->!EXPORT_SECTIONS.contains(name)).toList();
        if(!unknown.isEmpty())throw new IllegalStateException("export section not declared: "+String.join(",",unknown));
        List<String> missing=EXPORT_SECTIONS.stream().filter(name->sections.get(name)==null||sections.get(name).isBlank()).toList();
        if(!missing.isEmpty())throw new IllegalStateException("export section missing: "+String.join(",",missing));
        StringBuilder text=new StringBuilder("PitayaFlow 逐题复盘\n");
        for(String name:EXPORT_SECTIONS)text.append(sections.get(name)).append('\n');
        return text.toString();
    }

    private static String metaSection(String mediaId,String taskId,JsonNode result,boolean stale,Object generatedBy) {
        StringBuilder text=new StringBuilder();
        text.append("媒体：").append(mediaId).append("\n任务：").append(taskId).append("\n来源：")
                .append(result.path("source_id").asText()).append(" 修订 ").append(result.path("source_revision").asLong())
                .append(" 哈希 ").append(result.path("source_sha256").asText()).append("\n题目边界修订：")
                .append(result.path("outline_revision").asLong()).append("\n报告状态：").append(stale?"历史过期（输入已更新）":"当前")
                .append("\n生成版本：").append(generatedByLine(generatedBy)).append("\n材料选择修订：")
                .append(result.path("selection_revision").asLong()).append("\n选中背景材料（仅供评价背景）：");
        if(result.path("materials").isEmpty())text.append("\n未选择");
        else {
            text.append('\n');
            for(JsonNode material:result.path("materials")) {
                text.append(clean(material.path("name").asText())).append(" [")
                        .append(clean(material.path("material_id").asText())).append("] 修订 ")
                        .append(material.path("revision").asLong()).append(" sha256 ").append(clean(material.path("sha256").asText())).append('\n');
            }
        }
        return text.toString().stripTrailing();
    }

    private static String questionsSection(JsonNode result,RefRoleText roles) {
        StringBuilder text=new StringBuilder();
        int number=0;
        for(JsonNode question:result.path("questions")){
            text.append("题 ").append(++number).append(" [").append(clean(AnswerStatus.label(question.path("status").asText()))).append("]\n");
            // PF-MR2-07 A: an older report recorded no roles, so a 待确认 question says so once instead.
            String legacy=roles.legacyNotice(result,question);
            if(legacy!=null)text.append(legacy).append('\n');
            text.append("问题原文：\n");
            appendRefs(text,question.path("question_refs"),result,roles);text.append("原回答：\n");appendRefs(text,question.path("answer_refs"),result,roles);
            text.append("已覆盖：");appendItems(text,question.path("covered_points"));text.append("缺口：");appendItems(text,question.path("gaps"));
            JsonNode diagnosis=question.path("quality_diagnosis");
            if(diagnosis.isObject()&&"AI_SUGGESTION".equals(diagnosis.path("ai_label").asText())) {
                text.append("轨 B AI 诊断建议（非客观事实评分）：\n")
                        .append("考察意图：").append(clean(diagnosis.path("question_intent").asText())).append('\n')
                        .append("答偏提示：").append(clean(diagnosis.path("relevance_flag").asText())).append('\n')
                        .append("技术风险：");appendItems(text,diagnosis.path("technical_risks"));
                text.append("STAR 缺口：");appendItems(text,diagnosis.path("star_gaps"));
                text.append("诊断分档：").append(clean(diagnosis.path("diagnostic_tier").asText())).append('\n')
                        .append(clean(diagnosis.path("disclaimer").asText())).append('\n');
            }
            JsonNode materialBackground=question.path("material_background");
            if(materialBackground.isArray()&&!materialBackground.isEmpty()) {
                text.append("材料背景（非发言证据）：\n");
                for(JsonNode ref:materialBackground) {
                    text.append(clean(ref.path("material_id").asText()))
                            .append(" 修订 ").append(ref.path("revision").asLong()).append(": ").append(clean(ref.path("quote").asText())).append('\n');
                }
            }
            boolean practiceUnavailable=question.path("practice_suggestion").path("available").isBoolean()
                    &&!question.path("practice_suggestion").path("available").asBoolean();
            String practiceKind=practiceUnavailable?"不适用（本题练习建议已降级）":PracticeCardRules.kindLabel(question.path("practice_card"));
            text.append("待确认／无法评价原因：").append(clean(reasonLine(question,result.path("degradations")))).append("\n准备建议（非录音原话）：")
                    .append(clean(question.path("advice").asText())).append('\n');
            // PF-MR2-07 B: the server decides this from the status, in front of the practice card and the
            // revised answer; the suggestions stay, the reader is told they may rest on someone else's words.
            String advice=roles.adviceNotice(question);
            if(advice!=null)text.append(advice).append('\n');
            text.append("练习目标：").append(clean(question.path("practice_card").path("goal").asText()))
                    .append("\n练习类型：").append(practiceKind)
                    .append("\n原题定位：").append(clean(PracticeCardRules.sourceLabel(question)))
                    .append("\n证据缺口：").append(clean(question.path("practice_card").path("evidence_gap").asText()));
            if(question.path("practice_card").has("practice_targets")) {
                text.append("\n针对缺口：").append(clean(PracticeCardRules.targetLabel(question)));
            }
            text.append("\n下一步：").append(clean(question.path("practice_card").path("next_step").asText()))
                    .append("\n准备性追问：").append(clean(question.path("practice_card").path("follow_up").asText()));
            if(question.path("practice_card").has("follow_up_deeper")) {
                text.append("\n答不出就问自己这条：").append(clean(question.path("practice_card").path("follow_up_deeper").asText()));
            }
            text.append("\n参考表达（待核查）：").append(clean(question.path("practice_card").path("reference_answer").asText()))
                    .append("\n待核查：");appendItems(text,question.path("practice_card").path("to_verify"));
            for(JsonNode note:result.path("degradations")) {
                if(!question.path("id").asText().equals(note.path("question_id").asText()))continue;
                for(JsonNode code:note.path("reasons")) {
                    if(PracticeCardRules.isPracticeReason(code.asText())) {
                        text.append("练习降级原因：").append(PracticeCardRules.reasonLabel(code.asText())).append('\n');
                    }
                }
            }
            String revised=question.path("revised_answer").asText("");
            text.append("文字新版回答（练习稿，断言待核查）：")
                    .append(revised.isBlank()?"本次生成未包含文字新版回答":clean(revised)).append("\n");
        }
        for(JsonNode answer:result.path("practice_input")) {
            text.append("用户文字练习稿 ").append(clean(answer.path("question_id").asText()))
                    .append(" 修订 ").append(answer.path("revision").asLong()).append("（非录音原话）：")
                    .append(clean(answer.path("text").asText())).append('\n');
            // PF-MR2-05 B: the page renders the same lines from the same report_json.
            for(String line:PracticeCardRules.feedbackLines(result,answer.path("question_id").asText()))text.append(clean(line)).append('\n');
        }
        text.append("未分配／待确认原文：\n");appendRefs(text,result.path("unassigned_refs"),result,roles);
        return text.toString().stripTrailing();
    }

    /** Same text as review-degradation-reasons.json#unknown_role_in_group; PendingRoleExportTest compares them. */
    static final String PENDING_ROLE_REASON="题组里有说话人待确认的句段，本题无法评价";
    /**
     * PF-MR2-06: the reason line leads with the server's own reason when the group holds a 待确认
     * segment, then the model's text. The page renders the same order (ReviewPanel reason line).
     */
    static String reasonLine(JsonNode question,JsonNode degradations) {
        for(JsonNode note:degradations) {
            if(!question.path("id").asText().equals(note.path("question_id").asText()))continue;
            for(JsonNode code:note.path("reasons")) {
                if("unknown_role_in_group".equals(code.asText()))return PENDING_ROLE_REASON+"；"+question.path("reason").asText();
            }
        }
        return question.path("reason").asText();
    }
    private static void appendRefs(StringBuilder text,JsonNode refs,JsonNode report,RefRoleText roles){for(JsonNode ref:refs) {
        JsonNode start=ref.path("start_ms"),end=ref.path("end_ms");
        text.append('[');
        if(start.isIntegralNumber()&&start.canConvertToLong()&&start.asLong()>=0) {
            text.append(PracticeCardRules.timecode(start.asLong()));
            if(end.isIntegralNumber()&&end.canConvertToLong()&&end.asLong()>=start.asLong()) {
                text.append('–').append(PracticeCardRules.timecode(end.asLong()));
            }
        } else text.append("时间未记录");
        text.append("] ").append(clean(ref.path("text").asText()));
        String marker=roles.marker(report,ref);
        if(marker!=null)text.append('（').append(marker).append('）');
        text.append('\n');
    }}
    private static void appendItems(StringBuilder text,JsonNode items){if(items.isEmpty())text.append("无已确认条目");
        else {
            for(JsonNode item:items) {
                if(item.isObject()&&item.has("summary")) {
                    text.append(clean(item.path("summary").asText()));
                    String segId=clean(item.path("segment_id").asText(""));
                    if(!segId.isBlank())text.append(" [").append(segId).append(']');
                    text.append("；");
                } else {
                    text.append(clean(item.asText())).append("；");
                }
            }
        }
        text.append('\n');}
    private static String clean(String text){return text.replace('\r',' ').replace('\n',' ').replaceAll("[\\p{Cntrl}&&[^\\t]]"," ");}

    /** Read-only provenance projection; legacy configuration is never relabelled as response observation. */
    static String provenanceLine(JsonNode report){
        return ReviewProvenance.line(report);
    }

    /**
     * PF-PROVENANCE-01 B: the status is derived by the server from the transcript and the outline.
     * Saying so is the point of PF-STATUS-01; a report that predates the field must not be guessed at.
     */
    static String statusSourceLine(JsonNode report){
        if(report.path("report_schema").asInt(0)<4||!report.has("status_source")) {
            return "状态来源：来源未记录（旧报告没有记录派生来源），不要据此推断";
        }
        return "server_rule".equals(report.path("status_source").asText())
                ? "状态来源：由服务端按录音转写与题目边界派生，不是模型判断"
                : "状态来源："+clean(report.path("status_source").asText())+"（不是服务端规则，结论需人工核对）";
    }

    /** The stored disclosure when present; old reports say the source was not recorded instead of guessing. */
    static String disclosureLine(JsonNode report) {
        return ReviewProvenance.disclosure(report);
    }

    /** PF-PROVENANCE-01 C: which rules produced this report; a protocol change is a label, not an expiry. */
    private static String generatedByLine(Object raw){
        if(!(raw instanceof Map<?,?> value))return "来源未记录";
        return "rule "+value.get("rule_version")+"／model "+value.get("model_version")+"／tool "+value.get("tool_version")
                +(Boolean.TRUE.equals(value.get("current"))?"（当前规则）":"（旧版本生成，结论仍按当时的规则成立）");
    }
}
