package dev.pitayaflow.backend;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.file.Files;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.function.Executable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * PF-LV-13 Q1–Q6, Q8–Q11, Q18, Q20 and the tool window (work B) on real MySQL.
 *
 * <p>The bridge is a stub, but it is not a shortcut around the server: it reads units through the real
 * tool endpoint ({@code VideoQaService.authorized}, so the served set, the window, paging and the query
 * budget are all production code), calls {@code ready} the way bridge.mjs does, and hands back a frame
 * in the bridge_result shape. Everything after that — execution envelope, program gates, publication —
 * is the production run/publish path. The real DSH chain is {@code VideoQaDshTest}.
 */
@EnabledIfEnvironmentVariable(named="PF_S3_INTEGRATION",matches="1")
class VideoQaStorageTest {
    static final ObjectMapper MAPPER=new ObjectMapper();
    static JdbcTemplate db;static TransactionTemplate tx;static PolicySnapshots policies;static JobLease leases;
    static VideoSearchService search;static AgentProtocol protocol;static PublicVideoService videos;
    static long author,asker,other;
    static final String prefix="lv13_"+UUID.randomUUID().toString().replace("-","").substring(0,8);
    static final List<String> ids=new ArrayList<>();

    @BeforeAll static void setup() throws Exception {
        var source=new DriverManagerDataSource(System.getenv("PF_DB_URL"),"pf_s1",System.getenv("PF_DB_PASSWORD"));
        Flyway.configure().dataSource(source).load().migrate();
        db=new JdbcTemplate(source);tx=new TransactionTemplate(new DataSourceTransactionManager(source));
        for(String name:List.of(prefix+"a",prefix+"q",prefix+"o"))db.update("INSERT INTO pf_user(username,password_hash,role) VALUES(?,?,'USER')",name,"synthetic-test-only");
        author=db.queryForObject("SELECT id FROM pf_user WHERE username=?",Long.class,prefix+"a");
        asker=db.queryForObject("SELECT id FROM pf_user WHERE username=?",Long.class,prefix+"q");
        other=db.queryForObject("SELECT id FROM pf_user WHERE username=?",Long.class,prefix+"o");
        policies=new PolicySnapshots(db,MAPPER,"../../packages/contracts");
        leases=new JobLease(db,policies,()->{});
        var store=new ObjectStore(System.getenv("PF_MINIO_ENDPOINT"),System.getenv("PF_MINIO_ACCESS_KEY"),System.getenv("PF_MINIO_SECRET_KEY"),System.getenv("PF_MINIO_BUCKET"));
        var temps=new ProbeTempFiles(Files.createTempDirectory("pf-video-qa-probe-").toString());
        videos=new PublicVideoService(db,store,new Probe(MAPPER,"ffprobe",12),temps,tx);
        search=new VideoSearchService(db,videos);
        protocol=new AgentProtocol(MAPPER,"../../packages/contracts");
    }
    @AfterAll static void cleanup() {
        if(db==null)return;
        for(String id:ids) {
            db.update("DELETE f FROM pf_video_qa_feedback f JOIN pf_video_qa_turn t ON t.id=f.turn_id JOIN pf_video_qa_thread h ON h.id=t.thread_id WHERE h.video_id=?",id);
            db.update("DELETE t FROM pf_video_qa_turn t JOIN pf_video_qa_thread h ON h.id=t.thread_id WHERE h.video_id=?",id);
            db.update("DELETE FROM pf_video_qa_thread WHERE video_id=?",id);
            for(String job:db.queryForList("SELECT id FROM pf_job WHERE media_id=?",String.class,id)) {
                db.update("DELETE FROM pf_agent_grant WHERE job_id=?",job);db.update("DELETE FROM pf_outbox WHERE job_id=?",job);db.update("DELETE FROM pf_job WHERE id=?",job);
            }
            db.update("DELETE FROM pf_video_danmu WHERE video_id=?",id);
            db.update("DELETE FROM pf_video_segment WHERE video_id=?",id);
            db.update("DELETE FROM pf_video_stats WHERE video_id=?",id);
            db.update("DELETE FROM pf_public_video WHERE id=?",id);
        }
        db.update("DELETE FROM pf_user WHERE id IN (?,?,?)",author,asker,other);
        if(videos!=null)videos.stopHeartbeats();
    }

    // ---------------------------------------------------------------- seeding

    static String video(String status,long version) {
        String id=UUID.randomUUID().toString();ids.add(id);
        db.update("INSERT INTO pf_public_video(id,owner_id,object_key,title,content_sha256,size_bytes,duration_ms,source_version,status,rights_confirmed_at) VALUES(?,?,?,?,?,?,?,?,?,NOW(3))",
                id,author,"lv13-seed/"+id,"合成问答视频","a".repeat(64),1L,600_000L,version,status);
        db.update("INSERT INTO pf_video_stats(video_id) VALUES(?)",id);
        return id;
    }
    static long unit(String video,long version,long start,String type,String text) {
        var keys=new GeneratedKeyHolder();
        db.update(connection->{
            PreparedStatement statement=connection.prepareStatement("INSERT INTO pf_video_segment(video_id,source_version,start_ms,end_ms,source_type,text_content) VALUES(?,?,?,?,?,?)",Statement.RETURN_GENERATED_KEYS);
            statement.setString(1,video);statement.setLong(2,version);statement.setLong(3,start);statement.setLong(4,start+900);statement.setString(5,type);statement.setString(6,text);
            return statement;
        },keys);
        return keys.getKey().longValue();
    }
    /** 40 narration units; #5 and #20 talk about 分片上传, the rest share no bigram with the questions below. */
    record Course(String id,List<Long> narration,long visual,long interaction,long oldVersion) {}
    static Course course() {
        String id=video("PUBLISHED",2);
        var narration=new ArrayList<Long>();
        for(int index=0;index<40;index++) {
            String text=switch(index){
                case 5 -> "分片上传先把大文件切成固定大小的块。";
                case 20 -> "分片上传失败时只重传出错的那一块。";
                case 33 -> "限流保护下游服务，超出的请求排队等待。";
                default -> "填充内容编号"+index+"号。";
            };
            narration.add(unit(id,2,index*1000L,"NARRATION",text));
        }
        long visual=unit(id,2,20_500,"VISUAL","幻灯片：分片上传示意图。");
        long interaction=unit(id,2,21_500,"INTERACTION","互动：分片上传听懂了吗？");
        long old=unit(id,1,5_000,"NARRATION","旧版本：分片上传的老讲法。");
        return new Course(id,narration,visual,interaction,old);
    }

    // ---------------------------------------------------------------- stub bridge

    /** What the scripted model does once it has the tools; returns a draft, or a limit frame reason. */
    interface Script {Object run(Tools tools) throws Exception;}
    static final class Tools {
        final VideoQaService service;final JsonNode spec;int calls;
        Tools(VideoQaService service,JsonNode spec){this.service=service;this.spec=spec;}
        JsonNode read(String cursor,String query) {
            calls++;
            return service.authorized(spec.path("attempt_id").asText(),spec.path("grant_token").asText(),
                    spec.path("case_id").asText(),spec.path("owner_id").asText(),cursor,query);
        }
        JsonNode read(){return read(null,null);}
    }
    static JsonNode part(JsonNode page,String slot) {
        for(JsonNode part:page.path("context_envelope").path("parts")){if(slot.equals(part.path("slot").asText()))return part;}
        return MAPPER.missingNode();
    }
    /**
     * The trust context-envelope.json declares for a part's slot. The server sends slot/revision/payload
     * only (the contract validator rejects any other part field); pf-tools validates the envelope and the
     * model receives each part labelled with this trust (VideoQaDshTest Q7 checks the labelled prompt).
     */
    static String trust(JsonNode part) {
        try {
            for(JsonNode slot:MAPPER.readTree(java.nio.file.Files.readString(java.nio.file.Path.of("../../packages/contracts/context-envelope.json"))).path("slots")) {
                if(slot.path("key").asText().equals(part.path("slot").asText()))return slot.path("trust").asText();
            }
        } catch(Exception error) {throw new IllegalStateException(error);}
        return "";
    }
    static List<String> units(JsonNode page) {
        var out=new ArrayList<String>();
        for(JsonNode item:part(page,"reference_context").path("payload").path("units"))out.add(item.path("unit_id").asText());
        return out;
    }
    static ObjectNode draft(String status,Object... sentences) {
        ObjectNode draft=MAPPER.createObjectNode();draft.put("status",status);var array=draft.putArray("sentences");
        for(int index=0;index<sentences.length;index+=2) {
            var sentence=array.addObject();sentence.put("text",(String)sentences[index]);
            var cites=sentence.putArray("cites");for(String cite:(String[])sentences[index+1])cites.add(cite);
        }
        return draft;
    }
    static String[] cites(Object... ids) {
        String[] out=new String[ids.length];
        for(int index=0;index<ids.length;index++)out[index]=ids[index] instanceof Long id?VideoQaDraft.unitId(id):String.valueOf(ids[index]);
        return out;
    }
    static VideoQaService service(Script script) {return service(script,24_000);}
    static VideoQaService service(Script script,int charBudget) {
        return service(script,charBudget,VideoQaService.DEFAULT_TOP_HITS,VideoQaService.DEFAULT_NEIGHBOURS);
    }
    static VideoQaService service(Script script,int charBudget,int topHits,int neighbours) {
        return service(script,charBudget,topHits,neighbours,search);
    }
    static VideoQaService service(Script script,int charBudget,int topHits,int neighbours,VideoSearchService ranker) {
        AgentService bridge=mock(AgentService.class);
        VideoQaService[] holder=new VideoQaService[1];
        when(bridge.validResult(any())).thenAnswer(call->protocol.valid("bridge_result",call.getArgument(0)));
        try {
            when(bridge.invoke(any(),any(),any())).thenAnswer(call->{
                JsonNode spec=call.getArgument(0);
                assertTrue(protocol.valid("run_spec",spec),"the service hands the bridge a valid RunSpec");
                var tools=new Tools(holder[0],spec);
                Object outcome=script.run(tools);
                ObjectNode frame=MAPPER.createObjectNode();
                for(String key:List.of("task_id","run_id","attempt_id"))frame.put(key,spec.path(key).asText());
                frame.put("execution_epoch",spec.path("execution_epoch").asLong());
                frame.put("provider","pf-scripted");frame.put("model","pf-scripted");frame.put("response_model","unrecorded");
                JsonNode draft=outcome instanceof JsonNode node?node:MAPPER.createObjectNode();
                boolean usable=outcome instanceof JsonNode;
                frame.put("delivery_usable",usable);frame.put("delivery_reason",usable?"accepted":(String)outcome);
                var execution=frame.putObject("execution");execution.put("policy_hash",spec.path("policy_hash").asText());
                execution.put("requests_admitted",tools.calls+1);execution.put("requests_denied",0);
                execution.put("output_bytes",MAPPER.writeValueAsBytes(draft).length);execution.put("tool_calls",Math.max(1,tools.calls));
                frame.set("draft",draft);frame.putObject("validation").put("usable",true).put("reason","validated");
                frame.putArray("registered_tools").add("read_video_units");
                frame.putObject("cleanup").put("tree_stop_confirmed",true).put("home_removed",true);
                if(usable)holder[0].ready(spec.path("attempt_id").asText(),spec.path("grant_token").asText(),spec.path("case_id").asText(),spec.path("owner_id").asText());
                return frame;
            });
        } catch(Exception impossible) {throw new IllegalStateException(impossible);}
        var service=new VideoQaService(db,tx,MAPPER,leases,bridge,policies,ranker,"fixed-dsh","video-qa","success",true,180,charBudget,topHits,neighbours);
        service.onWebServerReady(webEvent());
        holder[0]=service;
        return service;
    }
    static org.springframework.boot.web.context.WebServerInitializedEvent webEvent() {
        var event=mock(org.springframework.boot.web.context.WebServerInitializedEvent.class,RETURNS_DEEP_STUBS);
        when(event.getWebServer().getPort()).thenReturn(8080);
        when(event.getApplicationContext().getEnvironment().getProperty("server.port",Integer.class,8080)).thenReturn(8080);
        return event;
    }
    static String key(){return "k"+UUID.randomUUID().toString().replace("-","");}
    static Map<String,Object> ask(VideoQaService service,long user,String video,long version,String question,String thread) {
        return service.accept(user,video,version,question,thread,key());
    }
    static Map<String,Object> job(String id){return db.queryForMap("SELECT status,failure_code,result_json FROM pf_job WHERE id=?",id);}
    static Map<String,Object> turn(String jobId){return db.queryForMap("SELECT id,thread_id,turn_no,status,answer_json FROM pf_video_qa_turn WHERE job_id=?",jobId);}
    static int status(Executable call){return assertThrows(ApiError.class,call).getStatusCode().value();}
    static String reason(Executable call){return assertThrows(ApiError.class,call).getReason();}
    static JsonNode tree(Object json){try{return MAPPER.readTree((String)json);}catch(Exception error){throw new IllegalStateException(error);}}

    @Test void focusIntersectsWholeUnitsAndPersistsForRewritesAndFollowUps() {
        var course=course();
        long first=course.narration().get(20),boundary=course.narration().get(21),outside=course.narration().get(5);
        // Keep a point OCR observation at the left edge. Exclude an interaction and the right edge.
        db.update("UPDATE pf_video_segment SET end_ms=start_ms,origin='OCR' WHERE id=?",course.visual());
        unit(course.id(),2,20_600,"INTERACTION","分片上传观众提问");
        VideoQaFocus scope=new VideoQaFocus(20_500,21_000);
        var ranker=mock(VideoSearchService.class);
        var service=service(tools->{
            JsonNode page=tools.read();
            assertEquals(List.of("u"+first,"u"+course.visual()),units(page));
            var reference=part(page,"reference_context").path("payload");
            assertEquals(20_500,reference.path("focus_start_ms").intValue());
            assertEquals(21_000,reference.path("focus_end_ms").intValue());
            assertEquals(20_000,reference.at("/units/0/start_ms").intValue(),"never trim the original quote");
            assertTrue(units(tools.read(null,"固定大小")).isEmpty(),"outside the time interval");
            assertEquals(List.of("u"+first,"u"+course.visual()),units(tools.read(null,"分片上传")));
            return draft("ANSWERED","原话",cites(first),"越界",cites(outside),"边界",cites(boundary));
        },24_000,5,3,ranker);
        String idem=key();
        var receipt=service.accept(asker,course.id(),2,"分片上传",null,idem,scope);
        assertEquals("existing",service.accept(asker,course.id(),2,"分片上传",null,idem,scope).get("status"));
        assertEquals(409,status(()->service.accept(asker,course.id(),2,"分片上传",null,idem,null)));
        String thread=(String)receipt.get("thread_id");
        service.run((String)receipt.get("job_id"));
        assertEquals(scope,service.thread(asker,course.id(),thread).get("focus"));
        assertEquals(404,status(()->service.thread(other,course.id(),thread)));
        assertEquals(404,status(()->ask(service,other,course.id(),2,"追问",thread)));
        assertEquals(400,status(()->service.accept(asker,course.id(),2,"改问",thread,key(),new VideoQaFocus(0,1_000))));
        String next=(String)ask(service,asker,course.id(),2,"概括这里",thread).get("job_id");
        service.run(next);
        for(String id:List.of((String)receipt.get("job_id"),next)) {
            assertEquals("ANSWERED",turn(id).get("status"));
            assertEquals(2,tree(turn(id).get("answer_json")).path("uncited_sentence_dropped").asInt());
        }
        verifyNoInteractions(ranker);
    }

    @Test void focusRejectsEmptyDenseOrInvalidTimeBeforeCreatingAnyJob() {
        String video=video("PUBLISHED",1);
        var service=service(tools->fail("invalid intervals never invoke the model"));
        unit(video,1,0,"NARRATION","在区间左侧截止");
        unit(video,1,1_100,"INTERACTION","只有观众评论");
        long earlier=unit(video,1,100,"VISUAL","画面早已切换");
        db.update("UPDATE pf_video_segment SET origin='OCR',end_ms=600000 WHERE id=?",earlier);
        assertEquals("QA_NO_TEXT_EVIDENCE",reason(()->service.accept(asker,video,1,"原文",null,key(),new VideoQaFocus(900,2_000))));
        assertEquals("SOURCE_RANGE_INVALID",reason(()->service.accept(asker,video,1,"原文",null,key(),new VideoQaFocus(599_000,600_001))));
        var inserts=new ArrayList<Object[]>();
        for(int i=0;i<=VideoQaFocus.MAX_UNITS;i++)inserts.add(new Object[]{video,i+1_000,i+1_001,"讲解"+i});
        db.batchUpdate("INSERT INTO pf_video_segment(video_id,source_version,start_ms,end_ms,source_type,text_content) VALUES(?,1,?,?,'NARRATION',?)",inserts);
        assertEquals("QA_FOCUS_TOO_DENSE",reason(()->service.accept(asker,video,1,"原文",null,key(),new VideoQaFocus(900,2_000))));
        assertEquals(0,db.queryForObject("SELECT COUNT(*) FROM pf_video_qa_thread WHERE video_id=?",Integer.class,video));
        assertEquals(0,db.queryForObject("SELECT COUNT(*) FROM pf_job WHERE media_id=?",Integer.class,video));
    }

    @Test void contradictionsAndUngroundedNumbersCannotBorrowUnrelatedCitations() {
        String id = video("PUBLISHED", 1);
        long segment = unit(id, 1, 1_000, "NARRATION", "请求超时为 250 毫秒。");
        unit(id, 1, 2_000, "NARRATION", "旁边另一个示例是 Redis，超时为 700 毫秒。");
        for (boolean valid : List.of(true, false)) {
            var qa = service(tools -> {
                assertEquals(2, units(tools.read()).size());
                return draft("ANSWERED", "请求超时为 700 毫秒。", cites(segment),
                        "请求超时使用 Redis 配置。", cites(segment),
                        valid ? "请求超时为 0.25 秒。" : "请求超时为 800 毫秒。", cites(segment));
            });
            String job = (String) ask(qa, asker, id, 1, "请求超时", null).get("job_id");
            qa.run(job);
            String expected = valid ? "ANSWERED" : "NO_EVIDENCE";
            assertEquals("SUCCEEDED", job(job).get("status"));
            assertEquals(expected, turn(job).get("status"));
            JsonNode answer = tree(turn(job).get("answer_json"));
            assertEquals(expected, answer.path("status").asText());
            assertEquals(valid ? 1 : 0, answer.path("sentences").size());
            assertEquals(valid ? 2 : 3, answer.path("unsupported_sentence_dropped").asInt(-1));
            assertEquals(0, answer.path("uncited_sentence_dropped").asInt(-1));
            assertEquals(answer, tree(job(job).get("result_json")));
        }
    }

    @Test void overviewReadsTimeDistributedContextWithoutReportingKeywordHits() {
        var course = course();
        var qa = service(tools -> {
            var initial = part(tools.read(), "reference_context").path("payload");
            assertTrue(initial.path("hits").isEmpty());
            var selected = initial.path("units");
            assertEquals("u" + course.narration().getFirst(), selected.get(0).path("unit_id").asText());
            assertEquals("u" + course.narration().getLast(), selected.get(selected.size() - 1).path("unit_id").asText());
            assertTrue(units(tools.read(null, "本课没有的技术名词")).isEmpty());
            return draft("NO_EVIDENCE");
        });
        String job = (String) ask(qa, asker, course.id(), 2, "请总结这门课", null).get("job_id");
        qa.run(job);
        assertEquals("NO_EVIDENCE", turn(job).get("status"));
    }

    @Test void overBudgetCourseRejectsBeforeEnqueueButAllowsAThinTimeSlice() {
        String id = video("PUBLISHED", 1);
        unit(id, 1, 0, "NARRATION", "限流策略");
        // 2,400 × 600 Han characters exceed four MiB of UTF-8.
        db.update("""
                INSERT INTO pf_video_segment(video_id,source_version,start_ms,end_ms,source_type,text_content)
                WITH RECURSIVE numbers(n) AS (SELECT 0 UNION ALL SELECT n + 1 FROM numbers WHERE n < 599)
                SELECT ?, 1, 10000 + n * 4 + seq, 10001 + n * 4 + seq, 'NARRATION', REPEAT('测', 600)
                FROM numbers CROSS JOIN (SELECT 0 seq UNION ALL SELECT 1 UNION ALL SELECT 2 UNION ALL SELECT 3) x
                """, id);
        var qa = service(tools -> {
            assertEquals(1, units(tools.read()).size());
            return draft("NO_EVIDENCE");
        });
        assertEquals("QA_FOCUS_TOO_DENSE", reason(() -> ask(qa, asker, id, 1, "限流", null)));
        assertEquals(0, db.queryForObject("SELECT COUNT(*) FROM pf_job WHERE media_id=?", Integer.class, id));
        String job = (String) qa.accept(asker, id, 1, "限流", null, key(), new VideoQaFocus(0, 2_000)).get("job_id");
        qa.run(job);
        assertEquals("NO_EVIDENCE", turn(job).get("status"));
    }

    @Test void translationSampleAloneCannotSupportAnAnswerEvenWhenTheCitationExists() {
        String id = video("PUBLISHED", 1);
        long segment = unit(id, 1, 1_000, "NARRATION", "Garbage collection and Java.");
        var qa = service(tools -> {
            var initial = part(tools.read(), "reference_context").path("payload");
            assertTrue(initial.path("hits").isEmpty());
            assertEquals(1, initial.path("units").size());
            return draft("ANSWERED", "夏天在海边可以看到海浪和沙滩上的海鸟飞翔。", cites(segment));
        });
        String job = (String) ask(qa, asker, id, 1, "Kafka 怎么配置？", null).get("job_id");
        qa.run(job);
        assertEquals("NO_EVIDENCE", turn(job).get("status"));
        JsonNode answer = tree(turn(job).get("answer_json"));
        assertEquals(1, answer.path("unsupported_sentence_dropped").asInt());
        assertEquals("u" + segment, answer.at("/served_units/0").asText());
    }

    @Test void crossScriptQuestionCanReformulateWithoutInventingAnInitialMatch() {
        String id = video("PUBLISHED", 1);
        long segment = unit(id, 1, 1_000, "NARRATION", "The clock uses a monotonic time source.");
        var qa = service(tools -> {
            var initial = part(tools.read(), "reference_context").path("payload");
            assertTrue(initial.path("hits").isEmpty());
            assertEquals(1, initial.path("units").size());
            assertTrue(units(tools.read(null, "时钟")).isEmpty());
            var retry = part(tools.read(null, "clock"), "reference_context").path("payload");
            assertEquals("u" + segment, retry.at("/hits/0").asText());
            return draft("ANSWERED", "时钟使用单调时间源。", cites(segment));
        });
        String job = (String) ask(qa, asker, id, 1, "时钟用什么时间源？", null).get("job_id");
        qa.run(job);
        assertEquals("ANSWERED", turn(job).get("status"));
    }

    @Test void focusedBilingualHitUsesTheRealCueAndCannotReadOutsideTheWindow() {
        String id = video("PUBLISHED", 1);
        long earlier = unit(id, 1, 0, "NARRATION", "Outside: a message queue.");
        long actual = unit(id, 1, 7_000, "NARRATION", "A message queue buffers incoming work.");
        var qa = service(tools -> {
            var page = part(tools.read(), "reference_context").path("payload");
            assertEquals(List.of("u" + actual), MAPPER.convertValue(page.path("hits"), List.class));
            assertEquals(1, page.path("units").size());
            assertEquals("A message queue buffers incoming work.", page.at("/units/0/text").asText());
            assertTrue(units(tools.read(null, "Outside")).isEmpty());
            return draft("ANSWERED", "消息队列缓冲接入的工作。", cites(actual), "更早的讲解。", cites(earlier));
        });
        String job = (String) qa.accept(asker, id, 1, "消息队列如何起作用？", null, key(),
                new VideoQaFocus(6_900, 8_000)).get("job_id");
        qa.run(job);
        JsonNode answer = tree(turn(job).get("answer_json"));
        assertEquals("ANSWERED", turn(job).get("status"));
        assertEquals(1, answer.path("sentences").size());
        assertEquals(7_000, answer.at("/sentences/0/citations/0/start_ms").asLong());
    }

    @Test void reformulationAndFocusDoNotLegitimizeAnUnrelatedNamedProduct() {
        String id = video("PUBLISHED", 1);
        long segment = unit(id, 1, 2_000, "NARRATION", "Redis handles retries.");
        for (boolean focused : List.of(true, false)) {
            var qa = service(tools -> {
                var first = part(tools.read(), "reference_context").path("payload");
                assertTrue(first.path("hits").isEmpty());
                assertEquals("u" + segment, first.at("/units/0/unit_id").asText());
                if (!focused) assertEquals(List.of("u" + segment), units(tools.read(null, "retries")));
                return draft("ANSWERED", "Redis handles retries.", cites(segment));
            });
            String job = (String) qa.accept(asker, id, 1, "Kafka 如何重试？", null, key(),
                    focused ? new VideoQaFocus(1_800, 2_900) : null).get("job_id");
            qa.run(job);
            assertEquals("NO_EVIDENCE", turn(job).get("status"));
            assertEquals(1, tree(turn(job).get("answer_json")).path("unsupported_sentence_dropped").asInt());
        }
    }

    @Test void initialHitCannotLendItsSubjectToAnotherCitationOrRewrite() {
        String id = video("PUBLISHED", 1);
        long broker = unit(id, 1, 1_000, "NARRATION", "Kafka is a broker.");
        long other = unit(id, 1, 2_000, "NARRATION", "Redis handles retries.");
        for (boolean rewrite : List.of(true, false)) {
            var qa = service(tools -> {
                var page = tools.read();
                assertFalse(part(page, "reference_context").at("/payload/hits").isEmpty());
                assertTrue(units(page).contains("u" + broker));
                if (rewrite) page = tools.read(null, "retries");
                assertTrue(units(page).contains("u" + other));
                return draft("ANSWERED", "Redis handles retries.", cites(other));
            });
            String job = (String) qa.accept(asker, id, 1, rewrite ? "Kafka 如何重试？" : "kafka 如何重试？", null,
                    key(), rewrite ? null : new VideoQaFocus(900, 3_000)).get("job_id");
            qa.run(job);
            var answer = tree(turn(job).get("answer_json"));
            assertEquals("NO_EVIDENCE", turn(job).get("status"));
            assertEquals("NO_EVIDENCE", answer.path("status").asText());
            assertEquals(1, answer.path("unsupported_sentence_dropped").asInt());
            assertEquals(0, answer.path("uncited_sentence_dropped").asInt());
        }
    }

    @Test void aNamedQuestionCanUseTwoRealCuesAndComparisonsCanCiteTheirSidesSeparately() {
        String id = video("PUBLISHED", 1);
        long broker = unit(id, 1, 1_000, "NARRATION", "Kafka is a broker.");
        long detail = unit(id, 1, 2_000, "NARRATION", "It handles retries.");
        long other = unit(id, 1, 3_000, "NARRATION", "Redis is a cache.");
        for (boolean comparison : List.of(true, false)) {
            var qa = service(tools -> {
                assertEquals(3, units(tools.read()).size());
                return draft("ANSWERED", "Kafka handles retries.", cites(broker, detail),
                        "Redis is a cache.", cites(other));
            });
            String question = comparison ? "对比 Kafka 和 Redis" : "Kafka 如何重试？";
            String job = (String) ask(qa, asker, id, 1, question, null).get("job_id");
            qa.run(job);
            var answer = tree(turn(job).get("answer_json"));
            assertEquals("ANSWERED", turn(job).get("status"));
            assertEquals(comparison ? 2 : 1, answer.path("sentences").size());
            assertEquals(2, answer.at("/sentences/0/citations").size());
            assertEquals(comparison ? 0 : 1, answer.path("unsupported_sentence_dropped").asInt());
        }
    }

    @Test void directPronounQuoteCanUseOnlyTheImmediatelyPrecedingReadSubject() {
        String id = video("PUBLISHED", 1);
        long prior = unit(id, 1, 1_000, "NARRATION", "这里介绍 Kafka。");
        String quote = "它的重试间隔是 30 秒。";
        long hit = unit(id, 1, 2_000, "NARRATION", quote);
        for (boolean inScope : List.of(true, false)) {
            var qa = service(tools -> {
                var page = tools.read();
                assertEquals(inScope, units(page).contains("u" + prior));
                assertTrue(units(page).contains("u" + hit));
                if (inScope) {
                    assertTrue(MAPPER.convertValue(part(page, "reference_context").at("/payload/hits"),
                            List.class).contains("u" + hit));
                }
                return draft("ANSWERED", quote, cites(hit), "它的重试间隔是 60 秒。", cites(hit),
                        "它的重试间隔超过 20 秒。", cites(hit));
            });
            String job = (String) qa.accept(asker, id, 1, "Kafka 的重试间隔是多少？", null, key(),
                    new VideoQaFocus(inScope ? 900 : 2_000, 3_000)).get("job_id");
            qa.run(job);
            var answer = tree(turn(job).get("answer_json"));
            assertEquals(inScope ? "ANSWERED" : "NO_EVIDENCE", turn(job).get("status"));
            assertEquals(inScope ? 1 : 0, answer.path("sentences").size());
            assertEquals(inScope ? 2 : 3, answer.path("unsupported_sentence_dropped").asInt());
            if (inScope) assertEquals("u" + hit, answer.at("/sentences/0/citations/0/unit_id").asText());
        }
    }

    @Test void translatedNounsCannotBorrowFromAnUncitedNeighbour() {
        String id = video("PUBLISHED", 1);
        long memory = unit(id, 1, 1_000, "NARRATION", "This example uses memory.");
        long database = unit(id, 1, 2_000, "NARRATION", "It also uses a database.");
        var qa = service(tools -> {
            assertEquals(List.of("u" + memory, "u" + database), units(tools.read()));
            String claim = "这个示例使用内存和数据库。";
            return draft("ANSWERED", claim, cites(memory), claim, cites(memory, database));
        });
        String job = (String) ask(qa, asker, id, 1, "示例如何使用内存和数据库？", null).get("job_id");
        qa.run(job);
        var answer = tree(turn(job).get("answer_json"));
        assertEquals("ANSWERED", turn(job).get("status"));
        assertEquals(1, answer.path("sentences").size());
        assertEquals(2, answer.at("/sentences/0/citations").size());
        assertEquals(1, answer.path("unsupported_sentence_dropped").asInt());
    }

    @Test void translationRequiresTheRightActorAndActionEvenWithTwoCitableCues() {
        String id = video("PUBLISHED", 1);
        long owner = unit(id, 1, 1_000, "NARRATION", "Atlas schedules workloads.");
        long other = unit(id, 1, 2_000, "NARRATION", "Orion deletes workloads.");
        for (boolean valid : List.of(true, false)) {
            var qa = service(tools -> {
                assertEquals(List.of("u" + owner, "u" + other), units(tools.read()));
                return draft("ANSWERED", "Atlas 删除工作负载。", cites(owner, other),
                        valid ? "Atlas 分配工作负载。" : "Atlas 执行工作负载。", cites(owner));
            });
            String job = (String) ask(qa, asker, id, 1, "Atlas 如何管理工作负载？", null).get("job_id");
            qa.run(job);
            var answer = tree(turn(job).get("answer_json"));
            assertEquals(valid ? "ANSWERED" : "NO_EVIDENCE", turn(job).get("status"));
            assertEquals(valid ? 1 : 2, answer.path("unsupported_sentence_dropped").asInt());
            if (valid) {
                assertEquals("u" + owner, answer.at("/sentences/0/citations/0/unit_id").asText());
                assertEquals("Atlas schedules workloads.", answer.at("/sentences/0/citations/0/text").asText());
            }
        }
    }

    @Test void focusedSummaryStillAllowsASpecificExcerptAcrossLanguages() {
        String id = video("PUBLISHED", 1);
        long segment = unit(id, 1, 2_000, "NARRATION", "Redis handles retries.");
        var qa = service(tools -> {
            assertEquals(List.of("u" + segment), units(tools.read()));
            return draft("ANSWERED", "Redis 处理重试。", cites(segment));
        });
        String job = (String) qa.accept(asker, id, 1, "概括这里", null, key(),
                new VideoQaFocus(1_800, 2_900)).get("job_id");
        qa.run(job);
        assertEquals("ANSWERED", turn(job).get("status"));
    }

    @Test void cachedPagesStillChargeEveryCallAndRecheckTheEvidenceRevision() {
        var course=course();
        var ranker=spy(search);
        var service=service(tools->{
            var page=tools.read();
            String cursor=page.path("next_cursor").asText();
            assertTrue(page.path("truncated").asBoolean());
            assertEquals(cursor,units(tools.read(cursor,null)).getFirst());
            assertEquals(1,tools.read(null,"限流").path("query_calls_remaining").asInt());
            assertEquals(0,tools.read(null,"限流").path("query_calls_remaining").asInt());
            assertTrue(reason(()->tools.read(null,"另一词")).startsWith("QUERY_BUDGET_EXCEEDED"));
            db.update("UPDATE pf_public_video SET evidence_revision=evidence_revision+1 WHERE id=?",course.id());
            assertEquals(404,status(tools::read),"a cached page cannot bypass revocation");
            return draft("NO_EVIDENCE");
        },12,5,3,ranker);
        String job=(String)ask(service,asker,course.id(),2,"分片上传",null).get("job_id");
        service.run(job);
        assertEquals("FAILED",job(job).get("status"));
        assertNull(turn(job).get("answer_json"));
        var snapshot = org.mockito.ArgumentCaptor.<List<Map<String, Object>>>captor();
        verify(ranker,times(1)).rankedSegmentIds(snapshot.capture(),eq("分片上传"));
        verify(ranker,times(1)).rankedSegmentIds(same(snapshot.getValue()),eq("限流"));
        assertEquals(course.narration().size(), snapshot.getValue().size());
        verifyNoMoreInteractions(ranker);
    }

    @Test void twoHourRepeatedTopicBenchmarkComparesGlobalAndMinuteSpecificRetrieval() {
        String video=video("PUBLISHED",1);
        db.update("UPDATE pf_public_video SET duration_ms=7200000 WHERE id=?",video);
        var inserts=new ArrayList<Object[]>();
        for(int i=0;i<1_200;i++) {
            String text=i%10==5?"缓存失效的例子"+(i/10):"继续讲解"+i;
            inserts.add(new Object[]{video,i*6_000,i*6_000+5_900,text});
        }
        db.batchUpdate("INSERT INTO pf_video_segment(video_id,source_version,start_ms,end_ms,source_type,text_content) VALUES(?,1,?,?,'NARRATION',?)",inserts);
        List<Map<String,Object>> all=db.query("SELECT id,start_ms,end_ms,text_content FROM pf_video_segment WHERE video_id=? ORDER BY start_ms,id",
                (rs,n)->Map.of("id","u"+rs.getLong("id"),"start_ms",rs.getLong("start_ms"),
                        "end_ms",rs.getLong("end_ms"),"text",rs.getString("text_content")),video);
        List<Long> ranked=search.rankedSegmentIds(all,"缓存失效");
        var global=VideoQaService.window(all,ranked,5,3);
        int baseline=0,focused=0;
        var globalIds=global.units().stream().map(unit->unit.get("id")).toList();
        for(int minute=0;minute<120;minute++) {
            long from=minute*60_000L;
            var focus=new VideoQaFocus(from,from+60_000);
            var within=all.stream().filter(unit->focus.overlaps("NARRATION",(long)unit.get("start_ms"),(long)unit.get("end_ms"))).toList();
            var chosen=VideoQaFocus.window(within,"缓存失效",true,5,3);
            Object target=all.get(minute*10+5).get("id");
            if(globalIds.contains(target))baseline++;
            if(chosen.hits().contains(target))focused++;
            assertEquals(7,chosen.units().size());
        }
        assertEquals(35,globalIds.size());
        assertEquals(5,baseline);
        assertEquals(120,focused);
        // Repeat the final minute through the actual tool and publication code.
        var service=service(tools->{
            var page=tools.read();
            assertEquals(7,units(page).size());
            return draft("ANSWERED","末段示例",cites(all.get(1195).get("id")));
        });
        String job=(String)service.accept(asker,video,1,"缓存失效",null,key(),new VideoQaFocus(7_140_000,7_200_000)).get("job_id");
        service.run(job);
        assertEquals("ANSWERED",turn(job).get("status"));
        assertEquals(7_170_000,tree(turn(job).get("answer_json")).at("/sentences/0/citations/0/start_ms").asInt());
    }

    @Test void scopedEvidenceCannotMaskAForeignCitationEvenOutsideTheInterval() {
        var course=course();
        long allowed=course.narration().get(20);
        var service=service(tools->{
            tools.read();
            return draft("ANSWERED","有效",cites(allowed),"跨版",cites(course.oldVersion()));
        });
        String job=(String)service.accept(asker,course.id(),2,"分片上传",null,key(),new VideoQaFocus(20_000,20_500)).get("job_id");
        service.run(job);
        assertEquals("QA_CITATION_FOREIGN",job(job).get("failure_code"));
        assertNull(turn(job).get("answer_json"));
    }

    @Test
    void staleWorkerFailureDoesNotMarkNewPendingTurnFailed() throws Exception {
        var course = course();
        var current = service(tools -> draft("NO_EVIDENCE"));
        String job = (String) ask(current, asker, course.id(), 2, "分片上传怎么做？", null).get("job_id");

        JobLease staleLeases = mock(JobLease.class);
        JobLease.Claim staleClaim = new JobLease.Claim(job, 4, "stale-token", "object-key", "a".repeat(64), 2, java.time.Duration.ofMinutes(1));
        when(staleLeases.claim(job, JobLease.Subject.VIDEO_QA)).thenReturn(staleClaim);
        when(staleLeases.fail(staleClaim, "QA_FAILED", JobLease.Subject.VIDEO_QA)).thenReturn(false);
        AgentService failingBridge = mock(AgentService.class);
        when(failingBridge.invoke(any(), any(), any())).thenThrow(new IllegalStateException("synthetic stale worker failure"));
        var staleWorker = new VideoQaService(db, tx, MAPPER, staleLeases, failingBridge, policies, search,
                "fixed-dsh", "video-qa", "success", true, 180, 24_000);
        staleWorker.onWebServerReady(webEvent());

        staleWorker.run(job);

        verify(staleLeases).fail(staleClaim, "QA_FAILED", JobLease.Subject.VIDEO_QA);
        assertEquals("PENDING", db.queryForObject("SELECT status FROM pf_video_qa_turn WHERE job_id=?", String.class, job));
    }

    @Test void boardTextIsAvailableWithoutNarrationButFailedOcrAndCommentsAreNot() {
        String id = video("PUBLISHED", 2);
        long failed = unit(id, 2, 2000L, "VISUAL", "板书占位错误信息");
        db.update("UPDATE pf_video_segment SET origin='OCR_FAILED' WHERE id=?", failed);
        unit(id, 2, 2200L, "INTERACTION", "板书存在其他观点");
        long board = unit(id, 2, 2300L, "VISUAL", "板书唯一词 MDC");
        var qa = service(tools -> {
            JsonNode page = tools.read();
            assertEquals(List.of(VideoQaDraft.unitId(board)), units(page));
            assertFalse(page.toString().contains("占位错误"));
            assertFalse(page.toString().contains("其他观点"));
            return draft("ANSWERED", "画面写有 MDC。", cites(board));
        });
        assertEquals("QA_NO_TEXT_EVIDENCE", reason(() -> ask(qa, asker, id, 2, "板书", null)));
        db.update("UPDATE pf_video_segment SET origin='OCR' WHERE id=?", board);
        var submitted = ask(qa, asker, id, 2, "板书", null);
        String jobId = (String) submitted.get("job_id");
        String thread = (String) submitted.get("thread_id");
        qa.run(jobId);
        JsonNode citation = tree(turn(jobId).get("answer_json")).at("/sentences/0/citations/0");
        assertEquals("OCR", citation.get("origin").asText());
        assertEquals("VISUAL", citation.get("source_type").asText());
        assertEquals(2300L, citation.get("start_ms").asLong());
        db.update("UPDATE pf_public_video SET evidence_revision=evidence_revision+1 WHERE id=?", id);
        assertEquals(true, qa.thread(asker, id, thread).get("read_only"));
        assertEquals("THREAD_STALE", reason(() -> ask(qa, asker, id, 2, "继续", thread)));
        String turnId = (String) submitted.get("turn_id");
        assertEquals("THREAD_STALE", reason(() -> qa.feedback(asker, id, turnId, "HELPFUL")));
        assertEquals(0, db.queryForObject("SELECT COUNT(*) FROM pf_video_qa_feedback WHERE turn_id=?", Integer.class, turnId));
    }

    @Test void reindexWhileTheModelIsAnsweringInvalidatesItsGrant() {
        var course = course();
        var qa = service(tools -> {
            tools.read();
            db.update("UPDATE pf_public_video SET evidence_revision=evidence_revision+1 WHERE id=?", course.id());
            assertEquals(404, status(tools::read));
            return draft("ANSWERED", "分片。", cites(course.narration().get(5)));
        });
        String jobId = (String) ask(qa, asker, course.id(), 2, "分片上传", null).get("job_id");
        qa.run(jobId);
        assertEquals("FAILED", job(jobId).get("status"));
        assertNull(turn(jobId).get("answer_json"));
    }

    // ---------------------------------------------------------------- work B: window and paging

    @Test void windowIsTopFiveHitsPlusThreeNeighboursMergedNarrationOnly() {
        var course=course();var seen=new ArrayList<JsonNode>();
        var service=service(tools->{seen.add(tools.read());return draft("NO_EVIDENCE");});
        String job=(String)ask(service,asker,course.id(),2,"分片上传怎么做？",null).get("job_id");
        service.run(job);
        JsonNode page=seen.getFirst();
        var expected=new ArrayList<String>();
        for(int index=2;index<=8;index++)expected.add(VideoQaDraft.unitId(course.narration().get(index)));
        for(int index=17;index<=23;index++)expected.add(VideoQaDraft.unitId(course.narration().get(index)));
        assertEquals(expected,units(page),"hits #5 and #20, three neighbours each side, merged, in time order");
        assertEquals(List.of(VideoQaDraft.unitId(course.narration().get(5)),VideoQaDraft.unitId(course.narration().get(20))),
                MAPPER.convertValue(part(page,"reference_context").path("payload").path("hits"),List.class));
        String text=page.toString();
        assertFalse(text.contains(VideoQaDraft.unitId(course.visual())+"\""),"VISUAL waits for LV-14");
        assertFalse(text.contains("互动：分片上传"),"INTERACTION is never served");
        assertFalse(text.contains("旧版本"),"another version is never served");
        assertEquals(1,page.path("pages").asInt());
        assertEquals(3,page.path("tool_call_limit").asInt(),"clamp(pages + 2, 3, 8)");
        assertTrue(page.path("next_cursor").isNull());
        for(JsonNode unit:part(page,"reference_context").path("payload").path("units")) {
            for(String field:List.of("unit_id","start_ms","end_ms","source_type","origin","text"))assertTrue(unit.has(field),field);
        }
        assertEquals("REFERENCE",trust(part(page,"reference_context")),"units sit in a slot the envelope contract marks untrusted");
        assertEquals("CONVERSATION",trust(part(page,"current_context")));
        assertEquals("分片上传怎么做？",part(page,"current_context").path("payload").path("question").asText());
    }

    @Test void q20SmallerTopHitsAndNeighboursShrinkTheServedWindow() {
        var course=course();
        var seen=new ArrayList<JsonNode>();
        var one=service(tools->{seen.add(tools.read());return draft("NO_EVIDENCE");},24_000,1,1);
        one.run((String)ask(one,asker,course.id(),2,"分片上传怎么做？",null).get("job_id"));
        var hitsOnly=service(tools->{seen.add(tools.read());return draft("NO_EVIDENCE");},24_000,2,0);
        hitsOnly.run((String)ask(hitsOnly,asker,course.id(),2,"分片上传怎么做？",null).get("job_id"));
        var narration=course.narration();
        assertEquals(List.of(VideoQaDraft.unitId(narration.get(4)),VideoQaDraft.unitId(narration.get(5)),VideoQaDraft.unitId(narration.get(6))),
                units(seen.get(0)),"top 1 hit, one neighbour each side");
        assertEquals(List.of(VideoQaDraft.unitId(narration.get(5))),
                MAPPER.convertValue(part(seen.get(0),"reference_context").path("payload").path("hits"),List.class));
        assertEquals(List.of(VideoQaDraft.unitId(narration.get(5)),VideoQaDraft.unitId(narration.get(20))),units(seen.get(1)),
                "top 2 hits, no neighbours");
    }

    @Test void pagingFollowsTheUnitCursorAndSetsTheToolCallLimit() {
        var course=course();var pages=new ArrayList<JsonNode>();
        var service=service(tools->{
            JsonNode page=tools.read();pages.add(page);
            while(!page.path("next_cursor").isNull()){page=tools.read(page.path("next_cursor").asText(),null);pages.add(page);}
            return draft("NO_EVIDENCE");
        },60);
        service.run((String)ask(service,asker,course.id(),2,"分片上传怎么做？",null).get("job_id"));
        int total=pages.getFirst().path("pages").asInt();
        assertTrue(total>1,"a 60-character budget pages the 14-unit window");
        assertEquals(total,pages.size());
        var all=new ArrayList<String>();for(JsonNode page:pages)all.addAll(units(page));
        assertEquals(14,all.size());assertEquals(14,new java.util.HashSet<>(all).size(),"no unit is repeated or skipped");
        assertEquals(Math.min(8,Math.max(3,total+2)),pages.getFirst().path("tool_call_limit").asInt());
    }

    // ---------------------------------------------------------------- Q1 Q2 Q3

    @Test void q1AnUnservedCitationDropsItsSentenceAndIsCounted() {
        var course=course();
        long hit=course.narration().get(5),far=course.narration().get(30);
        var service=service(tools->{tools.read();return draft("ANSWERED","先把大文件切块。",cites(hit),"再并行上传。",cites(far));});
        String job=(String)ask(service,asker,course.id(),2,"分片上传怎么做？",null).get("job_id");
        service.run(job);
        assertEquals("SUCCEEDED",job(job).get("status"));
        JsonNode answer=tree(turn(job).get("answer_json"));
        assertEquals("ANSWERED",answer.path("status").asText());
        assertEquals(1,answer.path("sentences").size());
        assertEquals("先把大文件切块。",answer.path("sentences").path(0).path("text").asText());
        assertEquals(1,answer.path("uncited_sentence_dropped").asInt());
        assertEquals("ANSWERED",turn(job).get("status"));
        JsonNode citation=answer.path("sentences").path(0).path("citations").path(0);
        assertEquals(5000,citation.path("start_ms").asLong());
        assertEquals("分片上传先把大文件切成固定大小的块。",citation.path("text").asText());
    }

    @Test void q2AForeignCitationRejectsTheDraftAndNothingIsPublished() {
        var course=course();var foreignVideo=course();
        long danmu=danmu(course.id());
        long hit=course.narration().get(5);
        for(String foreign:List.of("d"+danmu,VideoQaDraft.unitId(course.interaction()),VideoQaDraft.unitId(foreignVideo.narration().get(5)),VideoQaDraft.unitId(course.oldVersion()))) {
            var service=service(tools->{tools.read();return draft("ANSWERED","合法的一句。",cites(hit),"越界的一句。",new String[]{foreign});});
            String job=(String)ask(service,asker,course.id(),2,"分片上传怎么做？"+foreign,null).get("job_id");
            service.run(job);
            assertEquals("FAILED",job(job).get("status"),foreign);
            assertEquals("QA_CITATION_FOREIGN",job(job).get("failure_code"),foreign);
            assertNull(job(job).get("result_json"),foreign);
            assertEquals("FAILED",turn(job).get("status"),foreign);
            assertNull(turn(job).get("answer_json"),foreign+": no partial answer");
        }
    }
    static long danmu(String video) {
        var keys=new GeneratedKeyHolder();
        db.update(connection->{
            PreparedStatement statement=connection.prepareStatement("INSERT INTO pf_video_danmu(video_id,source_version,sender_id,playback_ms,text_content) VALUES(?,?,?,?,?)",Statement.RETURN_GENERATED_KEYS);
            statement.setString(1,video);statement.setLong(2,2);statement.setLong(3,other);statement.setLong(4,1000);statement.setString(5,"合成弹幕：分片上传");
            return statement;
        },keys);
        return keys.getKey().longValue();
    }

    @Test void q3ClaimingAnsweredWithoutALegalCitationPublishesNoEvidence() {
        var course=course();long far=course.narration().get(30);
        var service=service(tools->{tools.read();return draft("ANSWERED","看起来答了。",cites(far),"其实没证据。",new String[]{});});
        String job=(String)ask(service,asker,course.id(),2,"分片上传怎么做？",null).get("job_id");
        service.run(job);
        assertEquals("SUCCEEDED",job(job).get("status"));
        JsonNode answer=tree(turn(job).get("answer_json"));
        assertEquals("NO_EVIDENCE",answer.path("status").asText());
        assertEquals(0,answer.path("sentences").size());
        assertEquals(2,answer.path("uncited_sentence_dropped").asInt());
        assertEquals("NO_EVIDENCE",turn(job).get("status"));
    }

    // ---------------------------------------------------------------- Q4 Q5 Q6

    @Test void q4ExceededRoundsToolCallsOrDeadlineFailWithoutPartialResult() {
        var course=course();long hit=course.narration().get(5);
        Map<String,Script> cases=Map.of(
                "TOOL_CALL_LIMIT",tools->{tools.read();return "tool_call_limit";},
                "EXECUTION_DEADLINE",tools->{tools.read();return "deadline";},
                "OUTPUT_LIMIT",tools->{tools.read();return "output_limit";},
                "MODEL_CALL_LIMIT",tools->{tools.read();throw new IllegalStateException("DSH bridge exited 1 diagnostic=PF_BRIDGE_FAILURE=Error classification=MODEL_CALL_LIMIT tree_confirmed=true");});
        for(var entry:cases.entrySet()) {
            var service=service(entry.getValue());
            String job=(String)ask(service,asker,course.id(),2,"分片上传怎么做？"+entry.getKey(),null).get("job_id");
            service.run(job);
            assertEquals("FAILED",job(job).get("status"),entry.getKey());
            assertEquals(entry.getKey(),job(job).get("failure_code"));
            assertNull(job(job).get("result_json"),entry.getKey());
            assertNull(turn(job).get("answer_json"),entry.getKey());
            assertEquals("FAILED",turn(job).get("status"),entry.getKey());
        }
        // The server-side tool endpoint enforces the same call ceiling the plugin does.
        var refused=new ArrayList<String>();
        var service=service(tools->{
            for(int call=0;call<4;call++){try{tools.read();}catch(ApiError error){refused.add(error.getReason());}}
            return draft("ANSWERED","切块。",cites(hit));
        });
        service.run((String)ask(service,asker,course.id(),2,"分片上传怎么做？endpoint",null).get("job_id"));
        assertEquals(1,refused.size(),"the fourth call is over clamp(1 + 2, 3, 8)");
        assertTrue(refused.getFirst().startsWith("TOOL_CALL_LIMIT"),refused.getFirst());
    }

    @Test void q5ANewVersionDuringExecutionIsNotPublished() {
        var course=course();long hit=course.narration().get(5);
        var service=service(tools->{
            tools.read();
            // The author replaces and republishes while the attempt runs.
            db.update("UPDATE pf_public_video SET source_version=source_version+1 WHERE id=?",course.id());
            return draft("ANSWERED","切块。",cites(hit));
        });
        String job=(String)ask(service,asker,course.id(),2,"分片上传怎么做？",null).get("job_id");
        service.run(job);
        assertEquals("FAILED",job(job).get("status"));
        assertEquals("VIDEO_VERSION_CHANGED",job(job).get("failure_code"));
        assertNull(turn(job).get("answer_json"));
        assertEquals(409,status(()->ask(service,asker,course.id(),2,"旧版本还能问吗？",null)));
    }

    @Test void q6TheThirdQueryIsAClassifiedErrorAndTheAttemptFinishes() {
        var course=course();long hit=course.narration().get(33);var refusals=new ArrayList<String>();var served=new ArrayList<String>();
        var service=service(tools->{
            served.addAll(units(tools.read(null,"限流")));
            served.addAll(units(tools.read(null,"排队等待")));
            try {tools.read(null,"下游服务");} catch(ApiError error) {refusals.add(error.getStatusCode().value()+" "+error.getReason());}
            return draft("ANSWERED","超出的请求排队。",cites(hit));
        });
        String job=(String)ask(service,asker,course.id(),2,"请求太多怎么办？",null).get("job_id");
        service.run(job);
        assertEquals(1,refusals.size());
        assertTrue(refusals.getFirst().startsWith("409 QUERY_BUDGET_EXCEEDED"),refusals.getFirst());
        assertTrue(served.contains(VideoQaDraft.unitId(hit)),"a query window is served like the question window");
        assertEquals("SUCCEEDED",job(job).get("status"),"the attempt finishes normally");
        assertEquals("ANSWERED",tree(turn(job).get("answer_json")).path("status").asText());
    }

    // ---------------------------------------------------------------- Q8 follow-up

    @Test void q8FollowUpCarriesOnlyGatedSentencesAndNeverAutoServesOldCitations() {
        var course=course();long hit=course.narration().get(5),far=course.narration().get(30),limit=course.narration().get(33);
        var first=service(tools->{tools.read();return draft("ANSWERED","切成固定大小的块。",cites(hit),"被删的一句不该再出现。",cites(far));});
        var accepted=ask(first,asker,course.id(),2,"分片上传怎么做？",null);
        first.run((String)accepted.get("job_id"));
        String thread=(String)accepted.get("thread_id");
        var history=new ArrayList<JsonNode>();
        var second=service(tools->{
            JsonNode page=tools.read();history.add(page);
            assertFalse(units(page).contains(VideoQaDraft.unitId(hit)),"the follow-up window does not reach #5");
            return draft("ANSWERED","沿用上一轮的引用。",cites(hit),"本轮下发的单元。",cites(limit));
        });
        var followUp=ask(second,asker,course.id(),2,"限流和排队有关系吗？",thread);
        assertEquals(2,((Number)followUp.get("turn_no")).intValue());
        second.run((String)followUp.get("job_id"));
        JsonNode memory=part(history.getFirst(),"memory_context");
        assertEquals("REFERENCE",trust(memory));
        String carried=memory.toString();
        assertTrue(carried.contains("分片上传怎么做？"),"the earlier question is carried");
        assertTrue(carried.contains("切成固定大小的块。"),"the gated sentence is carried");
        assertTrue(carried.contains(VideoQaDraft.unitId(hit)),"with its citation ids");
        assertFalse(carried.contains("被删的一句"),"a dropped sentence is never carried");
        JsonNode answer=tree(turn((String)followUp.get("job_id")).get("answer_json"));
        assertEquals(1,answer.path("sentences").size(),"the old citation is not served in this attempt");
        assertEquals("本轮下发的单元。",answer.path("sentences").path(0).path("text").asText());
        assertEquals(1,answer.path("uncited_sentence_dropped").asInt());
    }

    // ---------------------------------------------------------------- Q9 Q10 Q11

    @Test void q9OthersGetNotFoundAndWithdrawDeletesThreadsTurnsAndFeedback() {
        var course=course();long hit=course.narration().get(5);
        var service=service(tools->{tools.read();return draft("ANSWERED","切块。",cites(hit));});
        var accepted=ask(service,asker,course.id(),2,"分片上传怎么做？",null);
        service.run((String)accepted.get("job_id"));
        String thread=(String)accepted.get("thread_id"),turnId=(String)accepted.get("turn_id");
        service.feedback(asker,course.id(),turnId,"HELPFUL");
        assertEquals(404,status(()->service.thread(other,course.id(),thread)));
        assertEquals(404,status(()->service.feedback(other,course.id(),turnId,"NOT_HELPFUL")));
        assertEquals(404,status(()->service.thread(asker,UUID.randomUUID().toString(),thread)),"thread under another video id");
        assertEquals(1,((List<?>)service.thread(asker,course.id(),thread).get("turns")).size());
        videos.withdraw(course.id(),author,2);
        assertEquals(404,status(()->service.thread(asker,course.id(),thread)));
        assertEquals(0,db.queryForObject("SELECT COUNT(*) FROM pf_video_qa_thread WHERE id=?",Integer.class,thread));
        assertEquals(0,db.queryForObject("SELECT COUNT(*) FROM pf_video_qa_turn WHERE thread_id=?",Integer.class,thread));
        assertEquals(0,db.queryForObject("SELECT COUNT(*) FROM pf_video_qa_feedback WHERE turn_id=?",Integer.class,turnId));
    }

    @Test void q10RepeatedFeedbackKeepsOneRowAndNeverChangesTheAnswer() {
        var course=course();long hit=course.narration().get(5);
        var service=service(tools->{tools.read();return draft("ANSWERED","切块。",cites(hit));});
        var accepted=ask(service,asker,course.id(),2,"分片上传怎么做？",null);
        String job=(String)accepted.get("job_id"),turnId=(String)accepted.get("turn_id");
        service.run(job);
        var before=turn(job);
        service.feedback(asker,course.id(),turnId,"HELPFUL");
        service.feedback(asker,course.id(),turnId,"WRONG_EVIDENCE");
        assertEquals(1,db.queryForObject("SELECT COUNT(*) FROM pf_video_qa_feedback WHERE turn_id=?",Integer.class,turnId));
        assertEquals("WRONG_EVIDENCE",db.queryForObject("SELECT verdict FROM pf_video_qa_feedback WHERE turn_id=?",String.class,turnId));
        assertEquals(before,turn(job),"feedback does not change the answer or its status");
        assertEquals(400,status(()->service.feedback(asker,course.id(),turnId,"LOVE_IT")));
    }

    /**
     * Q18 (r1.1): feedback against a withdraw-style cleanup. Connection A locks the video row exclusively and
     * deletes the turn's feedback and the turn, without committing; feedback for that turn is then sent from
     * another thread. Feedback must take the video row (shared) before it reads the turn or inserts, so it
     * queues behind A and, once A commits, finds no turn: a 404. Reading first and letting the insert's
     * foreign-key check meet the deleted turn instead ends in a foreign-key failure (a 500) or a deadlock.
     */
    @Test void q18FeedbackQueuesBehindTheVideoRowAndThenSeesTheDeletedTurnAsNotFound() throws Exception {
        var course=course();long hit=course.narration().get(5);
        var service=service(tools->{tools.read();return draft("ANSWERED","切块。",cites(hit));});
        var accepted=ask(service,asker,course.id(),2,"分片上传怎么做？",null);
        service.run((String)accepted.get("job_id"));
        String turnId=(String)accepted.get("turn_id");
        service.feedback(asker,course.id(),turnId,"HELPFUL");
        var pool=Executors.newSingleThreadExecutor();
        try(var a=db.getDataSource().getConnection()) {
            a.setAutoCommit(false);
            try(var lock=a.prepareStatement("SELECT id FROM pf_public_video WHERE id=? FOR UPDATE")) {lock.setString(1,course.id());lock.executeQuery().close();}
            try(var delete=a.prepareStatement("DELETE FROM pf_video_qa_feedback WHERE turn_id=?")) {delete.setString(1,turnId);assertEquals(1,delete.executeUpdate());}
            try(var delete=a.prepareStatement("DELETE FROM pf_video_qa_turn WHERE id=?")) {delete.setString(1,turnId);assertEquals(1,delete.executeUpdate());}
            var feedback=pool.submit(()->service.feedback(asker,course.id(),turnId,"NOT_HELPFUL"));
            Thread.sleep(700);
            assertFalse(feedback.isDone(),"feedback waits while connection A holds the video row and the deleted rows");
            a.commit();
            Throwable outcome=assertThrows(ExecutionException.class,()->feedback.get(30,TimeUnit.SECONDS)).getCause();
            assertInstanceOf(ApiError.class,outcome,()->"feedback must end as a classified 404, not "+outcome);
            assertEquals(404,((ApiError)outcome).getStatusCode().value());
        } finally {
            pool.shutdownNow();
        }
        assertEquals(0,db.queryForObject("SELECT COUNT(*) FROM pf_video_qa_feedback WHERE turn_id=?",Integer.class,turnId),"no orphan feedback row");
        assertEquals(0,db.queryForObject("SELECT COUNT(*) FROM pf_video_qa_turn WHERE id=?",Integer.class,turnId));
    }

    @Test void q11ABusyUserIsRefusedAndAReplayedKeyReturnsTheSameJob() {
        var course=course();
        var service=service(tools->draft("NO_EVIDENCE"));
        String sameKey=key();
        var first=service.accept(asker,course.id(),2,"第一问",null,sameKey);
        var replay=service.accept(asker,course.id(),2,"第一问",null,sameKey);
        assertEquals(first.get("job_id"),replay.get("job_id"),"same key, same job");
        ask(service,asker,course.id(),2,"第二问",null);
        var busy=assertThrows(ApiError.class,()->ask(service,asker,course.id(),2,"第三问",null));
        assertEquals(429,busy.getStatusCode().value());
        assertEquals("QA_BUSY",busy.getReason());
        assertEquals(first.get("job_id"),service.accept(asker,course.id(),2,"第一问",null,sameKey).get("job_id"),"a replay is answered before the busy check");
        assertEquals(409,status(()->service.accept(asker,course.id(),2,"换了问题",null,sameKey)),"same key, different question");
        assertEquals(2,db.queryForObject("SELECT COUNT(*) FROM pf_job WHERE owner_id=? AND media_id=? AND operation='VIDEO_QA'",Integer.class,asker,course.id()));
        for(String job:db.queryForList("SELECT id FROM pf_job WHERE owner_id=? AND media_id=? AND operation='VIDEO_QA'",String.class,asker,course.id()))service.run(job);
    }

    // ---------------------------------------------------------------- admission rules and stale threads

    @Test void admissionRulesThreadFullAndStaleThreadIsReadOnly() {
        var course=course();long hit=course.narration().get(5);
        var service=service(tools->{tools.read();return draft("ANSWERED","切块。",cites(hit));});
        assertEquals(404,status(()->ask(service,asker,video("DRAFT",1),1,"草稿能问吗？",null)));
        assertEquals(409,status(()->ask(service,asker,course.id(),1,"旧版本号",null)));
        assertEquals(400,status(()->ask(service,asker,course.id(),2,"问".repeat(201),null)));
        assertEquals(400,status(()->ask(service,asker,course.id(),2,"  ",null)));
        assertEquals(400,status(()->service.accept(asker,course.id(),2,"好问题",null,"short")));
        var accepted=ask(service,asker,course.id(),2,"第 1 轮",null);
        String thread=(String)accepted.get("thread_id");
        service.run((String)accepted.get("job_id"));
        for(int round=2;round<=5;round++)service.run((String)ask(service,asker,course.id(),2,"第 "+round+" 轮",thread).get("job_id"));
        var full=assertThrows(ApiError.class,()->ask(service,asker,course.id(),2,"第 6 轮",thread));
        assertEquals(409,full.getStatusCode().value());assertEquals("THREAD_FULL",full.getReason());
        assertEquals(404,status(()->ask(service,other,course.id(),2,"借用别人的线程",thread)));
        db.update("UPDATE pf_public_video SET source_version=3 WHERE id=?",course.id());
        var view=service.thread(asker,course.id(),thread);
        assertEquals(true,view.get("read_only"));
        assertEquals("THREAD_STALE", reason(() -> service.feedback(asker, course.id(), (String) accepted.get("turn_id"), "HELPFUL")));
        assertEquals("视频已更新",view.get("notice"));
        assertEquals(5,((List<?>)view.get("turns")).size());
        var stale=assertThrows(ApiError.class,()->ask(service,asker,course.id(),3,"新版本接着问",thread));
        assertEquals(409,stale.getStatusCode().value());assertEquals("THREAD_STALE",stale.getReason());
    }
}
