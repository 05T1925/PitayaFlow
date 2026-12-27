package dev.pitayaflow.backend;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockingDetails;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.function.Executable;
import org.mockito.stubbing.Answer;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * PF-LV-12 R1–R9 on real MySQL and MinIO: synthetic accounts, synthetic units, one generated MP4 and a
 * local HTTP ASR fixture (for the LV-10 units in R2). No supplier and no model is called anywhere.
 * R7 and R8 also write their readings to target/lv12/ for the report.
 */
@EnabledIfEnvironmentVariable(named="PF_S3_INTEGRATION",matches="1")
class VideoSearchStorageTest {
    static JdbcTemplate db;static TransactionTemplate tx;static ObjectStore store;
    static PublicVideoService videos;static VideoLearningService learning;static VideoSearchService search;
    static PublicVideoNarration narration;static JobService jobs;
    static HttpServer fixture;static Path tempDir,mp4;
    static long author,viewer;
    static final String prefix="lv12_"+UUID.randomUUID().toString().replace("-","").substring(0,8);
    static final List<String> ids=new ArrayList<>();
    static final AtomicReference<Runnable> afterQuery=new AtomicReference<>();
    static final Path OUT=Path.of("target","lv12");
    static final ObjectMapper mapper=new ObjectMapper();

    @BeforeAll static void setup() throws Exception {
        var source=new DriverManagerDataSource(System.getenv("PF_DB_URL"),"pf_s1",System.getenv("PF_DB_PASSWORD"));
        Flyway.configure().dataSource(source).load().migrate();
        db=new JdbcTemplate(source);tx=new TransactionTemplate(new DataSourceTransactionManager(source));
        store=new ObjectStore(System.getenv("PF_MINIO_ENDPOINT"),System.getenv("PF_MINIO_ACCESS_KEY"),System.getenv("PF_MINIO_SECRET_KEY"),System.getenv("PF_MINIO_BUCKET"));
        tempDir=Files.createTempDirectory("pf-lv12-");
        mp4=tempDir.resolve("synthetic.mp4");
        Process process=new ProcessBuilder("ffmpeg","-nostdin","-v","error","-f","lavfi","-i","color=c=blue:s=160x90:r=12:d=3",
                "-f","lavfi","-i","sine=frequency=440:duration=3","-c:v","mpeg4","-c:a","aac","-shortest","-y",mp4.toString())
                .redirectErrorStream(true).start();
        assertTrue(process.waitFor(20,TimeUnit.SECONDS));
        assertEquals(0,process.exitValue(),new String(process.getInputStream().readAllBytes()));
        for(String name:List.of(prefix+"a",prefix+"b"))db.update("INSERT INTO pf_user(username,password_hash,role) VALUES(?,?,'USER')",name,"synthetic-test-only");
        author=db.queryForObject("SELECT id FROM pf_user WHERE username=?",Long.class,prefix+"a");
        viewer=db.queryForObject("SELECT id FROM pf_user WHERE username=?",Long.class,prefix+"b");
        fixture=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        fixture.createContext("/v1/listen",exchange->{
            exchange.getRequestBody().readAllBytes();
            byte[] out=("{\"results\":{\"utterances\":[{\"start\":0.2,\"end\":1.2,\"transcript\":\"合成讲解：队列先排队再执行。\",\"speaker\":0,\"channel\":0},"
                    +"{\"start\":1.4,\"end\":2.6,\"transcript\":\"合成讲解：限流保护下游服务。\",\"speaker\":1,\"channel\":0}]}}").getBytes(StandardCharsets.UTF_8);
            try{exchange.sendResponseHeaders(200,out.length);try(var stream=exchange.getResponseBody()){stream.write(out);}}catch(Exception ignored){exchange.close();}
        });
        fixture.start();
        var probe=new Probe(mapper,"ffprobe",12);var temps=new ProbeTempFiles(tempDir.resolve("probe").toString());
        videos=new PublicVideoService(db,store,probe,temps,tx);
        learning=new VideoLearningService(db,videos,tx);
        search=new VideoSearchService(db,videos,()->{Runnable hook=afterQuery.get();if(hook!=null)hook.run();});
        var policies=new PolicySnapshots(db,mapper,"../../packages/contracts");
        var leases=new JobLease(db,policies,()->{});
        var asr=new DeepgramAsr(mapper,"http://127.0.0.1:"+fixture.getAddress().getPort()+"/v1/listen","fixture-only","nova-3",true);
        narration=new PublicVideoNarration(db,tx,store,probe,temps,leases,asr,mapper,policies,"ffmpeg",()->{});
        jobs=new JobService(db,tx,null,store,probe,mapper,temps,leases,null,null,null,policies,narration);
        Files.createDirectories(OUT);
    }
    @AfterEach void reset() {afterQuery.set(null);}
    @AfterAll static void cleanup() throws Exception {
        if(fixture!=null)fixture.stop(0);
        if(db!=null){
            for(String id:ids){
                for(String job:db.queryForList("SELECT id FROM pf_job WHERE media_id=?",String.class,id)){
                    db.update("DELETE FROM pf_outbox WHERE job_id=?",job);db.update("DELETE FROM pf_job WHERE id=?",job);
                }
                db.update("DELETE FROM pf_video_danmu WHERE video_id=?",id);
                db.update("DELETE FROM pf_video_unit WHERE video_id=?",id);
                db.update("DELETE FROM pf_video_segment WHERE video_id=?",id);
                var keys=db.queryForList("SELECT object_key FROM pf_public_video WHERE id=?",String.class,id);
                db.update("DELETE FROM pf_video_stats WHERE video_id=?",id);
                db.update("DELETE FROM pf_public_video WHERE id=?",id);
                for(String key:keys)try{store.remove(key);}catch(Exception ignored){/* seeded rows have no object */}
            }
            for(String key:db.queryForList("SELECT object_key FROM pf_video_retired_object WHERE object_key LIKE 'public-video/%'",String.class)){
                if(ids.stream().anyMatch(id->key.startsWith("public-video/"+id+"/"))){store.remove(key);db.update("DELETE FROM pf_video_retired_object WHERE object_key=?",key);}
            }
            if(author>0)db.update("DELETE FROM pf_user WHERE id IN (?,?)",author,viewer);
        }
        if(videos!=null)videos.stopHeartbeats();
        if(tempDir!=null)try(var paths=Files.walk(tempDir)){for(Path path:paths.sorted(java.util.Comparator.reverseOrder()).toList())Files.deleteIfExists(path);}
    }

    // ---------------------------------------------------------------- helpers

    /** A seeded public-video row (no object behind it; search never reads the object). */
    static String video(long owner,String status,long version,long durationMs) {
        String id=UUID.randomUUID().toString();ids.add(id);
        db.update("INSERT INTO pf_public_video(id,owner_id,object_key,title,content_sha256,size_bytes,duration_ms,source_version,status,rights_confirmed_at) "
                + "VALUES(?,?,?,?,?,?,?,?,?,NOW(3))",id,owner,"lv12-seed/"+id,"合成搜索视频","0".repeat(64),1L,durationMs,version,status);
        return id;
    }
    static long unit(String video,long version,long start,long end,String type,String text) {
        var keys=new GeneratedKeyHolder();
        db.update(connection->{
            PreparedStatement statement=connection.prepareStatement("INSERT INTO pf_video_segment(video_id,source_version,start_ms,end_ms,source_type,text_content) VALUES(?,?,?,?,?,?)",Statement.RETURN_GENERATED_KEYS);
            statement.setString(1,video);statement.setLong(2,version);statement.setLong(3,start);statement.setLong(4,end);statement.setString(5,type);statement.setString(6,text);
            return statement;
        },keys);
        return keys.getKey().longValue();
    }
    static Map<String,Object> find(String id,long version,String q,String mode) {return search.search(id,version,q,mode,VideoSearchService.Viewer.learner(viewer));}
    static Map<String,Object> findOwn(String id,long version,String q,String mode,long who) {return search.search(id,version,q,mode,VideoSearchService.Viewer.owner(who));}
    @SuppressWarnings("unchecked") static List<Map<String,Object>> items(Map<String,Object> result) {return (List<Map<String,Object>>)result.get("items");}
    static List<Long> segs(Map<String,Object> result) {return items(result).stream().map(item->((Number)item.get("segment_id")).longValue()).toList();}
    static int statusOf(Executable call) {return assertThrows(ApiError.class,call).getStatusCode().value();}
    static final List<String> MODES=List.of("QUESTION","KEYWORD");

    // ---------------------------------------------------------------- R1

    @Test void r1StopwordLettersAreSearchable() {
        String id=video(author,"PUBLISHED",1,60_000);
        long minio=unit(id,1,1000,4000,"NARRATION","我们用 MinIO 存放课程对象。");
        long java=unit(id,1,5000,8000,"NARRATION","后端服务用 Java 编写。");
        long meta=unit(id,1,9000,12000,"VISUAL","幻灯片：对象的 metadata 存在数据库表里。");
        unit(id,1,13000,15000,"NARRATION","无关的一致性哈希片段。");
        for(String mode:MODES){
            assertEquals(List.of(minio),segs(find(id,1,"minio",mode)),mode+" minio");
            assertEquals(List.of(java),segs(find(id,1,"java",mode)),mode+" java");
            assertEquals(List.of(meta),segs(find(id,1,"metadata",mode)),mode+" metadata");
        }
        assertEquals(minio,segs(find(id,1,"MinIO 存放什么？","QUESTION")).getFirst());
    }

    // ---------------------------------------------------------------- R2

    @Test void r2NewUnitsAreSearchableAtOnceIncludingLv10Asr() throws Exception {
        String id=(String)videos.upload(author,"合成讲解草稿",true,new MockMultipartFile("file","synthetic.mp4","video/mp4",Files.readAllBytes(mp4))).get("video_id");
        ids.add(id);
        assertTrue(items(findOwn(id,1,"幻灯片标题","QUESTION",author)).isEmpty());
        learning.addSegment(id,author,1,0,900,"VISUAL","手写画面：幻灯片标题是限流与排队",true);
        var handwritten=items(findOwn(id,1,"幻灯片标题","QUESTION",author));
        assertEquals(1,handwritten.size(),"a handwritten unit is searchable right after it is written");
        assertEquals("SYNTHETIC_SCRIPT",handwritten.getFirst().get("origin"));
        assertEquals("AUTHORED",handwritten.getFirst().get("time_precision"));
        String task=(String)narration.accept(author,id,1,"lv12_"+UUID.randomUUID().toString().replace("-","")).get("task_id");
        jobs.run(task);
        assertEquals("SUCCEEDED",db.queryForObject("SELECT status FROM pf_job WHERE id=?",String.class,task));
        var asr=items(findOwn(id,1,"限流保护下游服务","QUESTION",author));
        assertFalse(asr.isEmpty(),"LV-10 units are searchable as soon as the job commits");
        assertEquals("ASR",asr.getFirst().get("origin"));
        assertEquals("UTTERANCE",asr.getFirst().get("time_precision"));
        assertEquals("NARRATION",asr.getFirst().get("source_type"));
        assertEquals(1400L,((Number)asr.getFirst().get("start_ms")).longValue());
        assertEquals(404,statusOf(()->find(id,1,"限流保护下游服务","QUESTION")),"a draft is not public");
        videos.publish(id,author,1);
        var published=items(find(id,1,"限流保护下游服务","KEYWORD"));
        assertEquals(1,published.size());
        assertEquals("ASR",published.getFirst().get("origin"));
    }

    // ---------------------------------------------------------------- R3

    @Test void r3ChineseQuestionsHitAndShortInputIsAnEmptyList() {
        String id=video(author,"PUBLISHED",1,120_000);
        long ring=unit(id,1,10_000,15_000,"NARRATION","一致性哈希把节点和数据都放到一个环上。");
        long rendezvous=unit(id,1,20_000,25_000,"NARRATION","Rendezvous 哈希为每个节点单独打分。");
        long queue=unit(id,1,30_000,35_000,"NARRATION","修复流量必须限速，先排队再执行。");
        var ringHits=segs(find(id,1,"一致性哈希的环是什么样的？","QUESTION"));
        assertEquals(ring,ringHits.getFirst());
        assertFalse(ringHits.contains(queue),"a question never matches everything");
        assertEquals(queue,segs(find(id,1,"修复流量为什么要限速","QUESTION")).getFirst());
        assertEquals(List.of(ring),segs(find(id,1,"一致性 哈希","KEYWORD")),"keyword mode needs every word");
        assertTrue(segs(find(id,1,"哈希","QUESTION")).containsAll(List.of(ring,rendezvous)));
        for(String mode:MODES)for(String q:List.of("环","哈","？","？！。",",,,"," ","…")){
            assertTrue(items(find(id,1,q,mode)).isEmpty(),mode+" '"+q+"' is a 200 with no items");
        }
    }

    // ---------------------------------------------------------------- R4

    @Test void r4WithdrawnOldVersionsAndOthersDraftsStayHidden() {
        String withdrawn=video(author,"PUBLISHED",1,60_000);
        unit(withdrawn,1,1000,2000,"NARRATION","撤回前的令牌桶讲解。");
        assertEquals(1,items(find(withdrawn,1,"令牌桶","QUESTION")).size());
        videos.withdraw(withdrawn,author,1);
        for(String mode:MODES){
            assertEquals(404,statusOf(()->find(withdrawn,1,"令牌桶",mode)));
            assertEquals(404,statusOf(()->findOwn(withdrawn,1,"令牌桶",mode,author)));
        }
        String replaced=video(author,"PUBLISHED",2,60_000);
        unit(replaced,1,1000,2000,"NARRATION","旧版讲解：令牌桶。");
        long fresh=unit(replaced,2,3000,4000,"NARRATION","新版讲解：漏桶。");
        assertEquals(404,statusOf(()->find(replaced,1,"令牌桶","QUESTION")),"an old version is not searchable");
        assertEquals(404,statusOf(()->findOwn(replaced,1,"令牌桶","QUESTION",author)));
        assertTrue(items(find(replaced,2,"令牌桶","QUESTION")).isEmpty(),"old units never leak into the current version");
        assertEquals(List.of(fresh),segs(find(replaced,2,"漏桶","QUESTION")));
        String draft=video(author,"DRAFT",1,60_000);
        long draftUnit=unit(draft,1,1000,2000,"NARRATION","草稿里的滑动窗口讲解。");
        assertEquals(404,statusOf(()->find(draft,1,"滑动窗口","QUESTION")),"a draft is not public");
        assertEquals(404,statusOf(()->findOwn(draft,1,"滑动窗口","QUESTION",viewer)),"someone else's draft");
        assertEquals(List.of(draftUnit),segs(findOwn(draft,1,"滑动窗口","QUESTION",author)));
        assertEquals(404,statusOf(()->findOwn(draft,2,"滑动窗口","QUESTION",author)),"stale version for the owner too");
        String racing=video(author,"PUBLISHED",1,60_000);
        unit(racing,1,1000,2000,"NARRATION","检索期间被撤回的熔断讲解。");
        afterQuery.set(()->db.update("UPDATE pf_public_video SET status='WITHDRAWN' WHERE id=?",racing));
        assertEquals(404,statusOf(()->find(racing,1,"熔断","QUESTION")),"withdrawn between query and answer");
        String bumped=video(author,"PUBLISHED",1,60_000);
        unit(bumped,1,1000,2000,"NARRATION","检索期间被替换的降级讲解。");
        afterQuery.set(()->db.update("UPDATE pf_public_video SET source_version=2,status='DRAFT' WHERE id=?",bumped));
        assertEquals(404,statusOf(()->find(bumped,1,"降级","QUESTION")),"replaced between query and answer");
        String ownRace=video(author,"DRAFT",1,60_000);
        unit(ownRace,1,1000,2000,"NARRATION","作者检索期间被替换的重试讲解。");
        afterQuery.set(()->db.update("UPDATE pf_public_video SET source_version=2 WHERE id=?",ownRace));
        assertEquals(404,statusOf(()->findOwn(ownRace,1,"重试","QUESTION",author)));
    }

    // ---------------------------------------------------------------- R5

    @Test void r5InteractionUnitsAndDanmuNeverAppear() {
        String id=video(author,"PUBLISHED",1,60_000);
        long narrationUnit=unit(id,1,1000,3000,"NARRATION","缓存击穿要加互斥锁。");
        long visual=unit(id,1,4000,6000,"VISUAL","幻灯片：缓存击穿示意图。");
        long interaction=unit(id,1,7000,9000,"INTERACTION","观众互动：缓存击穿好难。");
        db.update("INSERT INTO pf_video_danmu(video_id,source_version,sender_id,playback_ms,text_content,client_event_id) VALUES(?,?,?,?,?,?)",
                id,1,viewer,2000,"弹幕：缓存击穿太难了",UUID.randomUUID().toString());
        for(String mode:MODES){
            for(var result:List.of(find(id,1,"缓存击穿",mode),findOwn(id,1,"缓存击穿",mode,author))){
                assertEquals(List.of(narrationUnit,visual),segs(result),mode);
                assertFalse(segs(result).contains(interaction));
                for(var item:items(result)){
                    assertFalse(String.valueOf(item.get("snippet")).contains("观众"));
                    assertFalse(String.valueOf(item.get("snippet")).contains("弹幕"));
                    assertNotEquals("INTERACTION",item.get("source_type"));
                }
            }
            assertTrue(items(find(id,1,"观众互动",mode)).isEmpty());
            assertTrue(items(find(id,1,"弹幕",mode)).isEmpty());
        }
    }

    // ---------------------------------------------------------------- R6

    @Test void r6SpecialCharactersOnlyMatchLiterally() {
        String id=video(author,"PUBLISHED",1,120_000);
        long percent=unit(id,1,1000,2000,"NARRATION","可用性目标是 100% 在线。");
        long hundred=unit(id,1,3000,4000,"NARRATION","共有 100 个节点和 1000 条记录，2010 年上线。");
        long underscore=unit(id,1,5000,6000,"NARRATION","变量名 a_b 表示乘积。");
        long lookalike=unit(id,1,7000,8000,"NARRATION","变量 axb 与 a-b 不同。");
        long backslash=unit(id,1,9000,10000,"NARRATION","缓存路径是 C:\\temp\\logs 目录。");
        long apostrophe=unit(id,1,11000,12000,"NARRATION","他说 it's fine 就好。");
        long quoted=unit(id,1,13000,14000,"NARRATION","引号里的 \"quoted\" 文字。");
        long paren=unit(id,1,15000,16000,"NARRATION","函数 f(x) 的取值。");
        unit(id,1,17000,18000,"NARRATION","完全无关的一致性哈希。");
        int total=9;
        assertEquals(List.of(percent),segs(find(id,1,"100%","KEYWORD")),"% is a literal percent sign");
        assertEquals(List.of(underscore),segs(find(id,1,"a_b","KEYWORD")),"_ is a literal underscore");
        assertEquals(List.of(backslash),segs(find(id,1,"C:\\temp","KEYWORD")),"\\ is a literal backslash");
        assertEquals(List.of(apostrophe),segs(find(id,1,"it's","KEYWORD")));
        assertEquals(List.of(quoted),segs(find(id,1,"\"quoted\"","KEYWORD")));
        assertEquals(List.of(paren),segs(find(id,1,"f(x)","KEYWORD")));
        assertTrue(items(find(id,1,"%%%% 一致","KEYWORD")).isEmpty(),"%%%% never widens a keyword");
        assertEquals(List.of(percent),segs(find(id,1,"100%","QUESTION")),"question mode keeps a LIKE metacharacter token literal");
        assertEquals(List.of(underscore),segs(find(id,1,"a_b","QUESTION")));
        assertFalse(segs(find(id,1,"a_b","QUESTION")).contains(lookalike));
        assertFalse(segs(find(id,1,"100%","QUESTION")).contains(hundred));
        for(String mode:MODES)for(String q:List.of("%","%%","_","__","\\","'","\"","(",")","%_\\","' OR '1'='1","\\%","%' --")){
            var hits=assertDoesNotThrow(()->find(id,1,q,mode),mode+" "+q);
            assertTrue(items(hits).size()<total,mode+" '"+q+"' never returns everything");
        }
    }

    // ---------------------------------------------------------------- R7

    @Test void r7PlanUsesTheSourceIndexAndLatencyIsMeasured() throws Exception {
        JsonNode course=mapper.readTree(Path.of("../../evals/video/synthetic-transcript-01.json").toFile());
        long span=course.path("video").path("duration_ms").asLong();
        String id=video(author,"PUBLISHED",1,span*4+1000);
        String noise=video(author,"PUBLISHED",1,span*4+1000);
        var rows=new ArrayList<Object[]>();
        for(String target:List.of(id,noise)){
            for(int copy=0;copy<4;copy++){
                for(JsonNode unit:course.path("units")){
                    rows.add(new Object[]{target,1L,unit.path("start_ms").asLong()+copy*span,unit.path("end_ms").asLong()+copy*span,"NARRATION",unit.path("text").asText()});
                }
            }
        }
        db.batchUpdate("INSERT INTO pf_video_segment(video_id,source_version,start_ms,end_ms,source_type,text_content) VALUES(?,?,?,?,?,?)",rows);
        assertEquals(1000,db.queryForObject("SELECT COUNT(*) FROM pf_video_segment WHERE video_id=? AND source_version=1",Integer.class,id));
        db.execute("ANALYZE TABLE pf_video_segment");
        var questions=new ArrayList<String>();
        for(JsonNode question:course.path("questions")){if(question.path("answerable").asBoolean())questions.add(question.path("text").asText());}
        String longest=questions.stream().max(java.util.Comparator.comparingInt(String::length)).orElseThrow();
        var report=new StringBuilder("PF-LV-12 R7 (1 000 units in the searched video, 1 000 in a second video; MySQL ")
                .append(db.queryForObject("SELECT VERSION()",String.class)).append(")\n");
        for(var probe:List.of(Map.entry("QUESTION",longest),Map.entry("KEYWORD","哈希 节点"))){
            var plan=VideoSearchService.plan(id,1,probe.getValue(),VideoSearchService.Mode.valueOf(probe.getKey()));
            assertNotNull(plan);
            var explain=db.queryForList("EXPLAIN "+plan.sql(),plan.args().toArray());
            report.append("EXPLAIN ").append(probe.getKey()).append(" terms=").append(plan.args().size()-2).append(": ").append(explain).append('\n');
            assertEquals(1,explain.size());
            assertEquals("ref",explain.getFirst().get("type"),probe.getKey()+" plan type");
            assertEquals("idx_video_segment_source",explain.getFirst().get("key"),probe.getKey()+" plan key");
        }
        var keywords=List.of("哈希","节点 副本","对象存储","minio","一致性","修复 限速","元数据","纠删码","租约","分片");
        for(int warm=0;warm<20;warm++)find(id,1,questions.get(warm%questions.size()),"QUESTION");
        for(String mode:MODES){
            var samples=new ArrayList<Long>();
            for(int round=0;round<200;round++){
                String q="QUESTION".equals(mode)?questions.get(round%questions.size()):keywords.get(round%keywords.size());
                long started=System.nanoTime();
                find(id,1,q,mode);
                samples.add((System.nanoTime()-started)/1000);
            }
            samples.sort(null);
            report.append(String.format("latency %s n=%d p50=%.2fms p95=%.2fms max=%.2fms (service call incl. both visibility checks; "
                    + "this test's DriverManagerDataSource opens a new connection for each of the 3 statements)%n",mode,samples.size(),
                    samples.get(samples.size()/2)/1000.0,samples.get((int)Math.ceil(samples.size()*0.95)-1)/1000.0,samples.getLast()/1000.0));
        }
        // The search statement alone on one open connection (what a pooled DataSource pays per search query).
        var single=new org.springframework.jdbc.datasource.SingleConnectionDataSource(System.getenv("PF_DB_URL"),"pf_s1",System.getenv("PF_DB_PASSWORD"),true);
        try {
            var pinned=new JdbcTemplate(single);
            for(String mode:MODES){
                var samples=new ArrayList<Long>();
                for(int round=0;round<220;round++){
                    String q="QUESTION".equals(mode)?questions.get(round%questions.size()):keywords.get(round%keywords.size());
                    var plan=VideoSearchService.plan(id,1,q,VideoSearchService.Mode.valueOf(mode));
                    long started=System.nanoTime();
                    pinned.queryForList(plan.sql(),plan.args().toArray());
                    if(round>=20)samples.add((System.nanoTime()-started)/1000);
                }
                samples.sort(null);
                report.append(String.format("statement %s n=%d p50=%.2fms p95=%.2fms max=%.2fms (search SQL only, one open connection, after 20 warm-up)%n",mode,samples.size(),
                        samples.get(samples.size()/2)/1000.0,samples.get((int)Math.ceil(samples.size()*0.95)-1)/1000.0,samples.getLast()/1000.0));
            }
        } finally {single.destroy();}
        Files.writeString(OUT.resolve("r7.txt"),report.toString());
    }

    // ---------------------------------------------------------------- R8

    /** Same hit rule as scripts/dev/lv-probes/metrics.mjs: jump point inside the gold range ±2 000 ms, distinct ranges, max matching. */
    static double recallAt(List<long[]> gold,List<long[]> candidates,int k) {
        var seen=new java.util.HashSet<String>();var pool=new ArrayList<List<Integer>>();
        for(int index=0;index<Math.min(candidates.size(),10);index++){
            long[] candidate=candidates.get(index);
            if(!seen.add(candidate[0]+":"+candidate[1]))continue;
            if(index+1>k)continue;
            var edges=new ArrayList<Integer>();
            for(int goldIndex=0;goldIndex<gold.size();goldIndex++){
                if(candidate[0]>=gold.get(goldIndex)[0]-2000&&candidate[0]<=gold.get(goldIndex)[1]+2000)edges.add(goldIndex);
            }
            pool.add(edges);
        }
        int[] owner=new int[gold.size()];java.util.Arrays.fill(owner,-1);int matched=0;
        for(int candidate=0;candidate<pool.size();candidate++){if(assign(candidate,pool,owner,new boolean[gold.size()]))matched++;}
        return (double)matched/gold.size();
    }
    private static boolean assign(int candidate,List<List<Integer>> pool,int[] owner,boolean[] visited) {
        for(int goldIndex:pool.get(candidate)){
            if(visited[goldIndex])continue;
            visited[goldIndex]=true;
            if(owner[goldIndex]==-1||assign(owner[goldIndex],pool,owner,visited)){owner[goldIndex]=candidate;return true;}
        }
        return false;
    }
    static int firstHit(List<long[]> gold,List<long[]> candidates) {
        for(int index=0;index<Math.min(candidates.size(),10);index++){
            for(long[] range:gold){if(candidates.get(index)[0]>=range[0]-2000&&candidates.get(index)[0]<=range[1]+2000)return index+1;}
        }
        return 0;
    }

    @Test void r8QuestionModeRecallOnTheLv01Units() throws Exception {
        JsonNode course=mapper.readTree(Path.of("../../evals/video/synthetic-transcript-01.json").toFile());
        JsonNode hard=mapper.readTree(Path.of("../../evals/video/syn-hard-01.json").toFile());
        String id=video(author,"PUBLISHED",1,course.path("video").path("duration_ms").asLong());
        var unitIds=new LinkedHashMap<Long,String>();
        for(JsonNode unit:course.path("units")){
            unitIds.put(unit(id,1,unit.path("start_ms").asLong(),unit.path("end_ms").asLong(),"NARRATION",unit.path("text").asText()),unit.path("unit_id").asText());
        }
        var report=new StringBuilder();var json=new ArrayList<Map<String,Object>>();
        double main=0;
        for(var set:List.of(Map.entry("LV-01",course),Map.entry("SYN-HARD",hard))){
            double sum1=0,sum3=0,sum5=0,mrr=0;int n=0;var byKind=new java.util.TreeMap<String,double[]>();
            for(JsonNode question:set.getValue().path("questions")){
                if(!question.path("answerable").asBoolean())continue;
                var gold=new ArrayList<long[]>();
                for(JsonNode range:question.path("gold_ranges"))gold.add(new long[]{range.get(0).asLong(),range.get(1).asLong()});
                var hits=items(find(id,1,question.path("text").asText(),"QUESTION"));
                var candidates=hits.stream().map(item->new long[]{((Number)item.get("start_ms")).longValue(),((Number)item.get("end_ms")).longValue()}).toList();
                double r5=recallAt(gold,candidates,5);int first=firstHit(gold,candidates);
                sum1+=recallAt(gold,candidates,1);sum3+=recallAt(gold,candidates,3);sum5+=r5;mrr+=first==0?0:1.0/first;n++;
                byKind.computeIfAbsent(question.path("kind").asText(),kind->new double[2]);
                byKind.get(question.path("kind").asText())[0]+=r5;byKind.get(question.path("kind").asText())[1]++;
                var top=hits.stream().limit(5).map(item->unitIds.get(((Number)item.get("segment_id")).longValue())).toList();
                json.add(Map.of("set",set.getKey(),"qid",question.path("qid").asText(),"kind",question.path("kind").asText(),"recall_at_5",r5,"first_hit_rank",first,"top5_units",top));
                report.append(String.format("%s %s %-10s R@5=%.3f first=%d top5=%s%n",set.getKey(),question.path("qid").asText(),question.path("kind").asText(),r5,first,top));
            }
            report.append(String.format("%s answerable n=%d R@1=%.3f R@3=%.3f R@5=%.3f MRR=%.3f%n",set.getKey(),n,sum1/n,sum3/n,sum5/n,mrr/n));
            for(var kind:byKind.entrySet())report.append(String.format("%s kind=%s n=%d R@5=%.3f%n",set.getKey(),kind.getKey(),(int)kind.getValue()[1],kind.getValue()[0]/kind.getValue()[1]));
            if("LV-01".equals(set.getKey()))main=sum5/n;
        }
        report.append(String.format("LV-01 QUESTION R@5=%.3f; LV-01 LIKE2 arm 0.840; difference %+.3f%n",main,main-0.84));
        Files.writeString(OUT.resolve("r8.txt"),report.toString());
        Files.writeString(OUT.resolve("r8.json"),mapper.writerWithDefaultPrettyPrinter().writeValueAsString(json));
        assertTrue(main>=0.80,"QUESTION mode R@5 on the LV-01 answerable questions was "+main);
    }

    // ---------------------------------------------------------------- R9

    @Test void r9SearchTouchesNoModelOrAgentBean() throws Exception {
        String id=video(author,"PUBLISHED",1,60_000);
        unit(id,1,1000,3000,"NARRATION","缓存击穿要加互斥锁。");
        Answer<Object> trip=invocation->{throw new AssertionError("model or agent bean touched: "+invocation.getMethod().getName());};
        var stubs=List.<Object>of(mock(AgentService.class,trip),mock(QuestionReviewService.class,trip),mock(DeepgramAsr.class,trip),
                mock(PublicVideoNarration.class,trip),mock(JobService.class,trip),mock(TranscriptService.class,trip),mock(AgentProtocol.class,trip));
        try(var context=new AnnotationConfigApplicationContext()){
            var beans=context.getBeanFactory();
            beans.registerSingleton("jdbcTemplate",db);beans.registerSingleton("publicVideoService",videos);
            for(Object stub:stubs)beans.registerSingleton("stub"+stub.getClass().getSimpleName()+System.identityHashCode(stub),stub);
            context.registerBean(VideoSearchService.class);context.registerBean(VideoSearchController.class);
            context.refresh();
            var mvc=MockMvcBuilders.standaloneSetup(context.getBean(VideoSearchController.class)).build();
            mvc.perform(get("/api/v1/videos/"+id+"/search").param("sourceVersion","1").param("q","缓存击穿怎么办").requestAttr("pf_user_id",viewer))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.items.length()").value(1))
                    .andExpect(jsonPath("$.items[0].origin").value("SYNTHETIC_SCRIPT")).andExpect(jsonPath("$.items[0].score").doesNotExist());
            mvc.perform(get("/api/v1/videos/"+id+"/search").param("sourceVersion","1").param("q","互斥锁").param("mode","KEYWORD").requestAttr("pf_user_id",viewer))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.items.length()").value(1));
            mvc.perform(get("/api/v1/videos/"+id+"/mine/search").param("sourceVersion","1").param("q","互斥锁").requestAttr("pf_user_id",author))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.items.length()").value(1));
            mvc.perform(get("/api/v1/videos/"+id+"/mine/search").param("sourceVersion","1").param("q","互斥锁").requestAttr("pf_user_id",viewer))
                    .andExpect(status().isNotFound());
            mvc.perform(get("/api/v1/videos/"+id+"/search").param("sourceVersion","1").param("q","x".repeat(101)).requestAttr("pf_user_id",viewer))
                    .andExpect(status().isBadRequest());
            for(Object stub:stubs)assertTrue(mockingDetails(stub).getInvocations().isEmpty(),"no call on "+stub.getClass().getSimpleName());
        }
    }
}
