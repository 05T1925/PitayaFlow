package dev.pitayaflow.backend;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * Persists the execution policy of every job and re-verifies it on claim. The constants
 * (window reasons, pinned versions, limits) are read from packages/contracts/policy-snapshot.json,
 * so the Java consumer and the Node contract cannot drift silently. A snapshot whose stored hash
 * no longer matches is refused with POLICY_SNAPSHOT_INVALID instead of being repaired.
 */
@Component
final class PolicySnapshots {
    static final String INVALID="POLICY_SNAPSHOT_INVALID";
    private final JdbcTemplate db;
    private final ObjectMapper mapper;
    private final List<String> windowReasons=new ArrayList<>();
    private final List<String> pinnedVersions=new ArrayList<>();
    private final long initialDeadlineMaxMillis;
    private final long reportWindowMinMillis;
    private final long reportWindowMaxMillis;
    private final int maxCallsMin;
    private final int maxCallsMax;
    private final JsonNode reviewDefaults;
    /** PF-LV-13: the VIDEO_QA limits (policy-snapshot.json videoQaExecution); the review defaults above are untouched. */
    private final JsonNode videoQaDefaults;
    /** PF-LV-12S: which operations get a review execution snapshot, and which tool each declares. */
    private final ScenarioRegistry scenarios;
    private enum Execution {PLAIN,REVIEW,VIDEO_QA}
    private static final Map<String,Execution> EXECUTIONS=Map.of("PROBE",Execution.PLAIN,"AGENT",Execution.PLAIN,
            "REVIEW",Execution.REVIEW,"VIDEO_ASR",Execution.PLAIN,"VIDEO_QA",Execution.VIDEO_QA);
    private static final long JS_SAFE_INTEGER_MAX=9_007_199_254_740_991L;

    PolicySnapshots(JdbcTemplate db,ObjectMapper mapper,@Value("${pf.agent.contracts-dir:packages/contracts}") String directory) {
        this.db=db;this.mapper=mapper;
        try {
            JsonNode schema=mapper.readTree(Files.readString(Path.of(directory,"policy-snapshot.json"),StandardCharsets.UTF_8));
            reviewDefaults=schema.path("reviewExecution");
            videoQaDefaults=schema.path("videoQaExecution");
            schema.path("windowReasons").forEach(node->windowReasons.add(node.asText()));
            schema.path("pinnedVersions").forEach(node->pinnedVersions.add(node.asText()));
            JsonNode limits=schema.path("limits");
            initialDeadlineMaxMillis=limits.path("initialDeadlineMaxMillis").asLong(1_200_000);
            reportWindowMinMillis=limits.path("reportWindowMinMillis").asLong(60_000);
            reportWindowMaxMillis=limits.path("reportWindowMaxMillis").asLong(21_600_000);
            maxCallsMin=limits.path("maxCalls").path(0).asInt(1);
            maxCallsMax=limits.path("maxCalls").path(1).asInt(500);
            // PF-LV-12S: every scenario's policy_operation must map to an execution strategy; a
            // registry that names an operation this class cannot snapshot refuses startup.
            scenarios=new ScenarioRegistry(mapper,Path.of(directory));
            scenarios.validateOperations(EXECUTIONS.keySet());
        } catch(Exception failure) {
            throw new IllegalStateException("POLICY_SNAPSHOT_CONTRACT_UNAVAILABLE",failure);
        }
    }

    /** Called inside the job-admission transaction, right after pf_job is inserted. */
    void record(String jobId) {
        record(jobId,"review");
    }
    void record(String jobId,String reviewMode) {
        var rows=db.queryForList("SELECT operation,created_at,deadline_at FROM pf_job WHERE id=?",jobId);
        if(rows.size()!=1) throw new IllegalStateException("job missing for policy snapshot: "+jobId);
        var row=rows.getFirst();
        Instant accepted=instant(row.get("created_at"));
        Instant deadline=instant(row.get("deadline_at"));
        if(deadline.isAfter(accepted.plusMillis(initialDeadlineMaxMillis))) deadline=accepted.plusMillis(initialDeadlineMaxMillis);
        Map<String,Object> body=body((String)row.get("operation"),accepted,deadline);
        if(EXECUTIONS.get(row.get("operation"))==Execution.REVIEW) {
            var execution=reviewDefaults.deepCopy();
            ((com.fasterxml.jackson.databind.node.ObjectNode)execution).put("deadline_ms",deadline.toEpochMilli()-accepted.toEpochMilli());
            body.put("reviewExecution",ReviewExecutionPolicy.read(execution).wire());
            boolean live=scenarios.liveMode(reviewMode);
            // PF-MODEL-01 B: must stay byte-equal to attempt-worker.mjs's live model; ReviewPolicyTest locks that.
            body.put("model",Map.of("id",live?"deepseek-flash":"pf-scripted","provider",live?"deepseek-official":"pf-scripted",
                    "name",live?"Configured DeepSeek":"Scripted model","revision","fixed-dsh", "adapterVersion","chat-native-v1","preparationRevision","prep-r2"));
            Map<String,Object> foreground=new LinkedHashMap<>(mapper.convertValue(body.get("foreground"),new com.fasterxml.jackson.core.type.TypeReference<Map<String,Object>>(){}));
            foreground.put("maxCalls",reviewDefaults.path("max_model_requests").asInt());body.put("foreground",foreground);
        }
        if(EXECUTIONS.get(row.get("operation"))==Execution.VIDEO_QA) {
            // PF-LV-13: a separate key, so a review snapshot keeps every byte it had (PolicySnapshotStorageTest pins it).
            var execution=videoQaDefaults.deepCopy();
            ((com.fasterxml.jackson.databind.node.ObjectNode)execution).put("deadline_ms",deadline.toEpochMilli()-accepted.toEpochMilli());
            body.put("videoQaExecution",VideoQaExecutionPolicy.read(execution).wire());
            boolean live=scenarios.liveMode(reviewMode);
            body.put("model",Map.of("id",live?"deepseek-flash":"pf-scripted","provider",live?"deepseek-official":"pf-scripted",
                    "name",live?"Configured DeepSeek":"Scripted model","revision","fixed-dsh", "adapterVersion","chat-native-v1","preparationRevision","prep-r2"));
            Map<String,Object> foreground=new LinkedHashMap<>(mapper.convertValue(body.get("foreground"),new com.fasterxml.jackson.core.type.TypeReference<Map<String,Object>>(){}));
            foreground.put("maxCalls",videoQaDefaults.path("max_model_requests").asInt());body.put("foreground",foreground);
        }
        String hash=hash(body);
        body.put("contentHash",hash);
        String invalid=rules(mapper.valueToTree(body));
        if(invalid!=null) throw new IllegalStateException(INVALID+": "+invalid);
        try {
            db.update("INSERT INTO pf_job_policy(job_id,snapshot_json,content_hash) VALUES(?,?,?)",jobId,mapper.writeValueAsString(body),hash);
        } catch(Exception failure) {
            throw new IllegalStateException("POLICY_SNAPSHOT_WRITE_FAILED",failure);
        }
    }

    /** The tool the scenario for this operation registers; blank when no scenario claims it. */
    String toolForOperation(String operation) {return scenarios.toolForOperation(operation).orElse("");}
    record ReviewBound(ReviewExecutionPolicy execution,String hash,String provider,String model,Instant effectiveDeadline) {}
    record VideoQaBound(VideoQaExecutionPolicy execution,String hash,String provider,String model,Instant effectiveDeadline) {}
    /** PF-LV-13: the policy operation a mode's scenario declares (UNKNOWN_SCENARIO_MODE for an unknown mode). */
    String operationForMode(String mode) {return scenarios.scenarioForMode(mode).policyOperation();}
    boolean liveMode(String mode) {return scenarios.liveMode(mode);}

    /** PF-LV-13: the signed VIDEO_QA admission snapshot; a missing or tampered one is refused. */
    VideoQaBound videoQa(String jobId) {
        if(verify(jobId)!=null)throw new IllegalStateException(INVALID);
        var rows=db.queryForList("SELECT snapshot_json,content_hash FROM pf_job_policy WHERE job_id=?",jobId);
        try {
            JsonNode snapshot=mapper.readTree((String)rows.getFirst().get("snapshot_json"));
            return new VideoQaBound(VideoQaExecutionPolicy.read(snapshot.path("videoQaExecution")),(String)rows.getFirst().get("content_hash"),
                    snapshot.path("model").path("provider").asText(),snapshot.path("model").path("id").asText(),
                    Instant.parse(snapshot.path("effectiveDeadline").asText()));
        } catch(Exception failure) {throw new IllegalStateException(INVALID,failure);}
    }

    /**
     * PF-MR2-01: what is left of the deadline the snapshot bound at admission.
     *
     * <p>This is the only number an attempt may spend. {@link ReviewExecutionPolicy#deadlineMillis()}
     * is the window recorded at admission — using it at execution time would hand a job that sat in
     * the queue a fresh full window, which is the opposite of a deadline. Zero or negative means the
     * deadline is gone and the attempt must not run or publish.
     */
    static long remainingMillis(Instant effectiveDeadline,Instant now) {
        return effectiveDeadline.toEpochMilli()-now.toEpochMilli();
    }

    /** Reads the signed admission snapshot, never manufactures missing REVIEW limits for old jobs. */
    ReviewBound review(String jobId) {
        if(verify(jobId)!=null)throw new IllegalStateException(INVALID);
        var rows=db.queryForList("SELECT snapshot_json,content_hash FROM pf_job_policy WHERE job_id=?",jobId);
        try {
            JsonNode snapshot=mapper.readTree((String)rows.getFirst().get("snapshot_json"));
            return new ReviewBound(ReviewExecutionPolicy.read(snapshot.path("reviewExecution")),(String)rows.getFirst().get("content_hash"),
                    snapshot.path("model").path("provider").asText(),snapshot.path("model").path("id").asText(),
                    Instant.parse(snapshot.path("effectiveDeadline").asText()));
        } catch(Exception failure) {throw new IllegalStateException(INVALID,failure);}
    }

    /** True when the job may proceed. A missing or tampered snapshot fails the job closed. */
    boolean allow(String jobId) {
        String reason=verify(jobId);
        if(reason==null) return true;
        db.update("UPDATE pf_job SET status='FAILED',failure_code=?,lease_until=NULL,claim_token=NULL,updated_at=NOW(3) WHERE id=? AND status IN ('QUEUED','RUNNING')",INVALID,jobId);
        return false;
    }

    /** Returns null when valid, otherwise the concrete failure (used by tests and logs). */
    String verify(String jobId) {
        var rows=db.queryForList("SELECT snapshot_json,content_hash FROM pf_job_policy WHERE job_id=?",jobId);
        if(rows.size()!=1) return "missing policy snapshot";
        String json=(String)rows.getFirst().get("snapshot_json");
        String stored=(String)rows.getFirst().get("content_hash");
        try {
            JsonNode snapshot=mapper.readTree(json);
            if(!stored.equals(snapshot.path("contentHash").asText())) return "content hash column mismatch";
            if(!stored.equals(hash(snapshot))) return "content hash mismatch";
            return rules(snapshot);
        } catch(Exception failure) {
            return "unreadable policy snapshot";
        }
    }

    /** Hash of a stored snapshot document; used by tests and cross-language vectors. */
    String contentHashOf(String snapshotJson) {
        try { return hash(mapper.readTree(snapshotJson)); }
        catch(Exception failure) { throw new IllegalStateException("POLICY_SNAPSHOT_UNREADABLE",failure); }
    }

    String validateSnapshotJson(String snapshotJson) {
        try {
            JsonNode snapshot=mapper.readTree(snapshotJson);
            String contentHash=snapshot.path("contentHash").asText();
            if(!contentHash.matches("[0-9a-f]{64}")) return "invalid contentHash";
            if(!contentHash.equals(hash(snapshot))) return "content hash mismatch";
            return rules(snapshot);
        } catch(Exception failure) {
            return "unreadable policy snapshot";
        }
    }

    /** Re-signs after a deadline change; the previous contentHash must no longer verify. */
    String finalizeSnapshot(String snapshotJson,Instant deadline,String reason) throws Exception {
        if(!windowReasons.contains(reason)) throw new IllegalArgumentException("invalid windowReason: "+reason);
        JsonNode snapshot;
        try { snapshot=mapper.readTree(snapshotJson); }
        catch(Exception failure) { throw new IllegalArgumentException(INVALID, failure); }
        if(snapshot==null||!snapshot.isObject()) throw new IllegalArgumentException(INVALID+": snapshot must be an object");
        String currentHash=snapshot.path("contentHash").asText();
        if(!currentHash.matches("[0-9a-f]{64}")||!currentHash.equals(hash(snapshot))) {
            throw new IllegalArgumentException(INVALID+": content hash mismatch");
        }
        String structure=rules(snapshot);
        if(structure!=null) throw new IllegalArgumentException(INVALID+": "+structure);
        Map<String,Object> body=toMap(snapshot);
        body.remove("contentHash");
        Instant accepted=Instant.parse(snapshot.path("acceptedAt").asText());
        if("FEEDBACK".equals(reason)) {
            Object businessNode=body.get("business");
            long window=businessNode instanceof Map<?,?> business && business.get("reportWindowMillis") instanceof Number number ? number.longValue() : 0;
            if(deadline.toEpochMilli()!=accepted.plusMillis(window).toEpochMilli()) throw new IllegalArgumentException("FEEDBACK deadline must equal acceptedAt+reportWindowMillis");
            body.put("windowReason","FEEDBACK");
            body.put("effectiveDeadline",deadline.toString());
        } else {
            if(deadline.isAfter(accepted.plusMillis(initialDeadlineMaxMillis))) throw new IllegalArgumentException("initial deadline exceeds acceptedAt+1200s");
            body.put("windowReason",reason);
            body.put("initialDeadline",deadline.toString());
            body.put("effectiveDeadline",deadline.toString());
        }
        String hash=hash(body);
        body.put("contentHash",hash);
        return mapper.writeValueAsString(body);
    }

    private String rules(JsonNode snapshot) {
        String shape=validateShape(snapshot);
        if(shape!=null) return shape;
        for(String path:pinnedVersions) {
            JsonNode node=snapshot;
            for(String key:path.split("\\.")) node=node.path(key);
            if(!node.isTextual() || node.asText().isBlank()) return "missing version: "+path;
        }
        if(!"1.0".equals(snapshot.path("schemaVersion").asText())) return "invalid schemaVersion";
        String reason=snapshot.path("windowReason").asText();
        if(!windowReasons.contains(reason)) return "invalid windowReason: "+reason;
        Instant accepted=parse(snapshot,"acceptedAt");
        Instant initial=parse(snapshot,"initialDeadline");
        Instant effective=parse(snapshot,"effectiveDeadline");
        if(accepted==null||initial==null||effective==null) return "invalid deadline";
        if(!initial.isAfter(accepted)) return "initialDeadline must be after acceptedAt";
        if(initial.toEpochMilli()-accepted.toEpochMilli()>initialDeadlineMaxMillis) return "initialDeadline exceeds acceptedAt+1200s";
        if(!effective.isAfter(accepted)) return "effectiveDeadline must be after acceptedAt";
        JsonNode reportWindow=snapshot.path("business").path("reportWindowMillis");
        if(!isSafeInteger(reportWindow)) return "invalid business.reportWindowMillis";
        long window=reportWindow.asLong();
        if(window<reportWindowMinMillis||window>reportWindowMaxMillis) return "reportWindowMillis out of range";
        if("FEEDBACK".equals(reason)) {
            if(effective.toEpochMilli()!=accepted.plusMillis(window).toEpochMilli()) return "FEEDBACK effectiveDeadline mismatch";
        } else if(!effective.equals(initial)) {return reason+" effectiveDeadline must equal initialDeadline";}
        int maxCalls=snapshot.path("foreground").path("maxCalls").asInt(-1);
        if(maxCalls<maxCallsMin||maxCalls>maxCallsMax) return "foreground.maxCalls out of range";
        if(EXECUTIONS.get(snapshot.path("business").path("resources").path("operation").asText())==Execution.REVIEW) {
            ReviewExecutionPolicy execution=ReviewExecutionPolicy.read(snapshot.path("reviewExecution"));
            if(execution.maxModelRequests()!=maxCalls||execution.deadlineMillis()!=effective.toEpochMilli()-accepted.toEpochMilli())return "review execution mismatch";
            if(!snapshot.path("model").path("provider").isTextual()||snapshot.path("model").path("provider").asText().isBlank())return "review provider missing";
        }
        if(EXECUTIONS.get(snapshot.path("business").path("resources").path("operation").asText())==Execution.VIDEO_QA) {
            VideoQaExecutionPolicy execution=VideoQaExecutionPolicy.read(snapshot.path("videoQaExecution"));
            if(execution.maxModelRequests()!=maxCalls||execution.deadlineMillis()!=effective.toEpochMilli()-accepted.toEpochMilli())return "video-qa execution mismatch";
            if(!snapshot.path("model").path("provider").isTextual()||snapshot.path("model").path("provider").asText().isBlank())return "video-qa provider missing";
        }
        return null;
    }

    private String validateShape(JsonNode snapshot) {
        if(snapshot==null||!snapshot.isObject()) return "snapshot must be an object";
        Set<String> required=Set.of("schemaVersion","semanticsVersion","contentHash","acceptedAt","initialDeadline","effectiveDeadline","windowReason","foreground","timeouts","context","business","model");
        for (String key : required) {
            if (!snapshot.has(key)) {
                return "missing field: " + key;
            }
        }
        for(String key:List.of("schemaVersion","semanticsVersion","contentHash","acceptedAt","initialDeadline","effectiveDeadline","windowReason")) {
            if(!snapshot.path(key).isTextual()) return "invalid field type: "+key;
        }
        for(String key:List.of("foreground","timeouts","context","business","model")) {
            if(!snapshot.path(key).isObject()) return "invalid field type: "+key;
        }
        JsonNode foreground=snapshot.path("foreground");
        String error=boundedInteger(foreground,"maxCalls",maxCallsMin,maxCallsMax);
        if(error!=null) return "foreground."+error;
        error=nonNegativeInteger(foreground,"tokenLimit"); if(error!=null) return "foreground."+error;
        error=boundedInteger(foreground,"tokenReservation",1,1_000_000_000); if(error!=null) return "foreground."+error;
        error=boundedInteger(foreground,"configuredTurns",1,100); if(error!=null) return "foreground."+error;
        error=boundedInteger(foreground,"effectiveTurns",1,100); if(error!=null) return "foreground."+error;
        error=boundedInteger(foreground,"consecutiveFailures",1,10); if(error!=null) return "foreground."+error;
        JsonNode context=snapshot.path("context");
        error=boundedInteger(context,"maxInputBytes",1024,4*1024*1024); if(error!=null) return "context."+error;
        error=nonNegativeInteger(context,"maxHistoryBytes");
        if(error!=null||context.path("maxHistoryBytes").asLong()>context.path("maxInputBytes").asLong()) return "context.maxHistoryBytes out of range";
        error=boundedInteger(context,"recentMessages",0,1000); if(error!=null) return "context."+error;
        error=boundedInteger(context,"recentBytes",0,4*1024*1024); if(error!=null) return "context."+error;
        JsonNode timeouts=snapshot.path("timeouts");
        for(String key:List.of("modelMillis","toolMillis","finalizeMillis","videoToolMillis","faqMillis","understandingMillis","emotionMillis","intentMillis")) {
            error=boundedInteger(timeouts,key,1,2_147_483_647); if(error!=null) return "timeouts."+error;
        }
        for (String key : List.of("deterministicRouting", "emotionEnabled")) {
            if (!timeouts.path(key).isBoolean()) {
                return "timeouts." + key + " must be boolean";
            }
        }
        JsonNode resources = snapshot.path("business").path("resources");
        if (!resources.isObject()) {
            return "invalid business.resources";
        }
        var resourceIterator = resources.fields();
        while (resourceIterator.hasNext()) {
            var item = resourceIterator.next();
            if (!item.getValue().isTextual() || item.getValue().asText().isBlank()) {
                return "invalid business.resources." + item.getKey();
            }
        }
        for (String key : List.of("id", "name", "revision", "adapterVersion", "preparationRevision")) {
            if (!snapshot.path("model").path(key).isTextual() || snapshot.path("model").path(key).asText().isBlank()) {
                return "invalid model." + key;
            }
        }
        return null;
    }

    private static String boundedInteger(JsonNode parent,String key,long min,long max) {
        JsonNode value=parent.path(key);
        return !isSafeInteger(value)||value.asLong()<min||value.asLong()>max ? key+" out of range" : null;
    }

    private static String nonNegativeInteger(JsonNode parent,String key) {
        JsonNode value=parent.path(key);
        return !isSafeInteger(value)||value.asLong()<0 ? key+" out of range" : null;
    }

    private static boolean isSafeInteger(JsonNode value) {
        return value.isIntegralNumber() && value.canConvertToLong() && value.asLong() >= -JS_SAFE_INTEGER_MAX
                && value.asLong() <= JS_SAFE_INTEGER_MAX;
    }

    private Map<String,Object> body(String operation,Instant accepted,Instant deadline) {
        Map<String,Object> foreground=new LinkedHashMap<>();
        foreground.put("maxCalls",8);foreground.put("tokenLimit",120000);foreground.put("tokenReservation",4000);
        foreground.put("configuredTurns",6);foreground.put("effectiveTurns",6);foreground.put("consecutiveFailures",3);
        foreground.put("finalizeEnabled",true);foreground.put("turnRuleVersion","analysis-turns-v1");
        Map<String,Object> timeouts=new LinkedHashMap<>();
        timeouts.put("modelMillis",120000);timeouts.put("toolMillis",30000);timeouts.put("finalizeMillis",30000);
        timeouts.put("videoToolMillis",20000);timeouts.put("faqMillis",5000);timeouts.put("understandingMillis",5000);
        timeouts.put("emotionMillis",5000);timeouts.put("intentMillis",5000);timeouts.put("deterministicRouting",true);timeouts.put("emotionEnabled",false);
        Map<String,Object> context=new LinkedHashMap<>();
        context.put("maxInputBytes",262144);context.put("maxHistoryBytes",131072);context.put("recentMessages",24);context.put("recentBytes",32768);
        context.put("envelopeVersion","1.0");context.put("projectionVersion","chat_native_v1");context.put("slotPolicyVersion","slots-v1");
        Map<String,Object> resources=new TreeMap<>();
        resources.put("operation",operation);
        Map<String,Object> business=new LinkedHashMap<>();
        business.put("reportWindowMillis",3600000);business.put("conditionsVersion","conditions-v1");business.put("completionVersion","completion-v1");business.put("resources",resources);
        Map<String,Object> model=new LinkedHashMap<>();
        model.put("id","synthetic-script");model.put("name","Synthetic script");model.put("revision","fixed-dsh");
        model.put("adapterVersion","chat-native-v1");model.put("preparationRevision","prep-r2");
        Map<String,Object> body=new LinkedHashMap<>();
        body.put("schemaVersion","1.0");body.put("semanticsVersion","s1-policy-v1");
        body.put("acceptedAt",accepted.toString());body.put("initialDeadline",deadline.toString());
        body.put("effectiveDeadline",deadline.toString());body.put("windowReason","STANDARD");
        body.put("foreground",foreground);body.put("timeouts",timeouts);body.put("context",context);
        body.put("business",business);body.put("model",model);
        return body;
    }

    private String hash(Object snapshot) {
        try {
            Map<String,Object> body=toMap(mapper.valueToTree(snapshot));
            body.remove("contentHash");
            byte[] canonical=mapper.writeValueAsString(sort(body)).getBytes(StandardCharsets.UTF_8);
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(canonical));
        } catch(Exception failure) {
            throw new IllegalStateException("POLICY_SNAPSHOT_HASH_FAILED",failure);
        }
    }

    @SuppressWarnings("unchecked")
    private Map<String,Object> toMap(JsonNode node) { return mapper.convertValue(node,Map.class); }

    private Object sort(Object value) {
        if(value instanceof Map<?,?> map) {
            Map<String,Object> sorted=new TreeMap<>();
            map.forEach((key,item)->sorted.put(String.valueOf(key),sort(item)));
            return sorted;
        }
        if(value instanceof List<?> list) return list.stream().map(this::sort).toList();
        return value;
    }

    private static Instant instant(Object value) {
        if(value instanceof Timestamp timestamp) return timestamp.toInstant();
        if(value instanceof java.util.Date date) return date.toInstant();
        throw new IllegalStateException("unexpected timestamp type: "+value);
    }

    private static Instant parse(JsonNode snapshot,String field) {
        try { return Instant.parse(snapshot.path(field).asText()); } catch(Exception ignored) { return null; }
    }
}
