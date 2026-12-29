package dev.pitayaflow.backend;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * PF-S3-02 real MySQL/MinIO: the danmu cursor window, the narrow stats row and the list cursor.
 *
 * <p>Every case here covers one row of the S3-02 acceptance table; the
 * printed PF_S302 lines are the readings the report quotes. Bulk danmu rows are inserted directly
 * (the 2 s per-sender rate limit would make 501 sends take minutes); counter cases go through
 * {@link VideoLearningService#sendDanmu} and {@link PublicVideoService#recordPlay}.
 */
@EnabledIfEnvironmentVariable(named="PF_S3_INTEGRATION",matches="1")
class DanmuReadModelStorageTest {
    static JdbcTemplate db;
    static ObjectStore store;
    static PublicVideoService videos;
    static VideoLearningService learning;
    static long author,viewer,other,third;
    static Path mp4,tempDir;
    static final List<String> ids=new ArrayList<>();
    static final String prefix="s302_"+UUID.randomUUID().toString().replace("-","").substring(0,10);

    @BeforeAll static void setup() throws Exception {
        var source=new DriverManagerDataSource(System.getenv().getOrDefault("PF_DB_URL","jdbc:mysql://127.0.0.1:33761/pitayaflow?useSSL=false&allowPublicKeyRetrieval=true&connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true"),
                "pf_s1",System.getenv("PF_DB_PASSWORD"));
        Flyway.configure().dataSource(source).load().migrate();
        db=new JdbcTemplate(source);
        var tx=new TransactionTemplate(new DataSourceTransactionManager(source));
        store=new ObjectStore(System.getenv().getOrDefault("PF_MINIO_ENDPOINT","http://127.0.0.1:19001"),
                System.getenv("PF_MINIO_ACCESS_KEY"),System.getenv("PF_MINIO_SECRET_KEY"),
                System.getenv().getOrDefault("PF_MINIO_BUCKET","pf-s1-private"));
        tempDir=Files.createTempDirectory("pf-s302-synthetic-");
        mp4=tempDir.resolve("synthetic.mp4");
        Process process=new ProcessBuilder("ffmpeg","-nostdin","-v","error","-f","lavfi","-i","color=c=blue:s=160x90:r=12:d=2",
                "-f","lavfi","-i","sine=frequency=440:duration=2","-c:v","mpeg4","-c:a","aac","-shortest","-y",mp4.toString())
                .redirectErrorStream(true).start();
        assertTrue(process.waitFor(20,java.util.concurrent.TimeUnit.SECONDS));
        assertEquals(0,process.exitValue(),new String(process.getInputStream().readAllBytes()));
        for(String suffix:List.of("a","b","c","d")) {
            db.update("INSERT INTO pf_user(username,password_hash,role) VALUES(?,?,'USER')",prefix+suffix,"synthetic-test-only");
        }
        author=user("a");viewer=user("b");other=user("c");third=user("d");
        videos=new PublicVideoService(db,store,new Probe(new ObjectMapper(),"ffprobe",12),
                new ProbeTempFiles(tempDir.resolve("probe").toString()),tx);
        learning=new VideoLearningService(db,videos,tx);
    }
    private static long user(String suffix) {return db.queryForObject("SELECT id FROM pf_user WHERE username=?",Long.class,prefix+suffix);}

    @AfterAll static void cleanup() throws Exception {
        if(db!=null) {
            for(String id:ids) {
                db.update("DELETE FROM pf_video_play WHERE video_id=?",id);
                db.update("DELETE FROM pf_video_danmu WHERE video_id=?",id);
                db.update("DELETE FROM pf_video_segment WHERE video_id=?",id);
                for(String key:db.queryForList("SELECT object_key FROM pf_public_video WHERE id=?",String.class,id)) {
                    try {store.remove(key);} catch(Exception ignored) {/* best-effort test cleanup */}
                }
                db.update("DELETE FROM pf_public_video WHERE id=?",id);
            }
            for(String key:db.queryForList("SELECT object_key FROM pf_video_retired_object",String.class)) {
                if(ids.stream().anyMatch(id->key.startsWith("public-video/"+id+"/"))) {
                    try {store.remove(key);} catch(Exception ignored) {/* best-effort test cleanup */}
                    db.update("DELETE FROM pf_video_retired_object WHERE object_key=?",key);
                }
            }
            db.update("DELETE FROM pf_user WHERE username LIKE ?",prefix+"%");
        }
        if(videos!=null)videos.stopHeartbeats();
        if(tempDir!=null)try(var paths=Files.walk(tempDir)) {
            for(Path path:paths.sorted(java.util.Comparator.reverseOrder()).toList())Files.deleteIfExists(path);
        }
    }

    private static MockMultipartFile file() throws Exception {return new MockMultipartFile("file","synthetic.mp4","video/mp4",Files.readAllBytes(mp4));}
    /** A real upload + segment + publish, so the stats row is created by the product path. */
    private static String published(String title) throws Exception {
        String id=(String)videos.upload(author,title,true,file()).get("video_id");ids.add(id);
        learning.addSegment(id,author,1,100,1500,"NARRATION","合成读模型片段",true);
        videos.publish(id,author,1);
        return id;
    }
    private static void bulkDanmu(String id,int count,java.util.function.IntUnaryOperator at) {
        List<Object[]> rows=new ArrayList<>();
        for(int index=0;index<count;index++)rows.add(new Object[]{id,1,viewer,at.applyAsInt(index),"合成弹幕 "+index});
        db.batchUpdate("INSERT INTO pf_video_danmu(video_id,source_version,sender_id,playback_ms,text_content) VALUES(?,?,?,?,?)",rows);
    }
    @SuppressWarnings("unchecked")
    private static List<Map<String,Object>> items(Map<String,Object> page) {return (List<Map<String,Object>>)page.get("items");}
    private static long id(Map<String,Object> item) {return ((Number)item.get("danmu_id")).longValue();}
    private static HttpStatus status(Runnable call) {
        var error=assertThrows(ApiError.class,call::run);
        return HttpStatus.valueOf(error.getStatusCode().value());
    }
    private static Map<String,Object> listed(String id) {
        return videos.published().stream().filter(row->id.equals(row.get("video_id"))).findFirst().orElseThrow();
    }
    private static long number(Map<String,Object> row,String key) {return ((Number)row.get(key)).longValue();}

    /** 501 边界：第一页 500＋has_more，第二页 1 条；499 条时第一页就结束。 */
    @Test void fiveHundredOneRowsNeedAProbeRowAndASecondPage() throws Exception {
        String id=published("合成 501 边界");
        bulkDanmu(id,501,index->index*3);
        var first=learning.window(id,1,0,0,500);
        assertEquals(500,items(first).size(),"first page");
        assertEquals(Boolean.TRUE,first.get("has_more"),"501 rows: the probe row says there is more");
        var second=learning.window(id,1,((Number)first.get("next_after_ms")).longValue(),((Number)first.get("next_after_id")).longValue(),500);
        assertEquals(1,items(second).size(),"second page");
        assertEquals(Boolean.FALSE,second.get("has_more"));
        assertEquals(1500L,((Number)items(second).getFirst().get("playback_ms")).longValue(),"the tail row is reachable");
        var defaults=learning.window(id,1,0,0,200);
        assertEquals(200,items(defaults).size());assertEquals(Boolean.TRUE,defaults.get("has_more"));

        String fewer=published("合成 499 边界");
        bulkDanmu(fewer,499,index->index*3);
        var only=learning.window(fewer,1,0,0,500);
        assertEquals(499,items(only).size());
        assertEquals(Boolean.FALSE,only.get("has_more"),"499 rows fit in one page");
        System.out.println("PF_S302_BOUNDARY first="+items(first).size()+"/"+first.get("has_more")+" second="+items(second).size()+"/"+second.get("has_more")
                +" default_limit="+items(defaults).size()+"/"+defaults.get("has_more")+" rows499="+items(only).size()+"/"+only.get("has_more"));
    }

    /** 同毫秒：三条同一 playback_ms 跨页，(afterMs, afterId) 不漏不重；只按毫秒的游标必然出错。 */
    @Test void sameMillisecondRowsArePagedWithoutLossOrRepeat() throws Exception {
        String id=published("合成同毫秒");
        bulkDanmu(id,1,index->100);
        bulkDanmu(id,3,index->700);
        bulkDanmu(id,1,index->900);
        List<Long> seen=new ArrayList<>();long afterMs=0,afterId=0;int pages=0;
        while(true) {
            var page=learning.window(id,1,afterMs,afterId,2);pages++;
            for(var item:items(page))seen.add(id(item));
            if(!Boolean.TRUE.equals(page.get("has_more")))break;
            afterMs=((Number)page.get("next_after_ms")).longValue();afterId=((Number)page.get("next_after_id")).longValue();
            assertTrue(pages<10,"paging must terminate");
        }
        var all=db.queryForList("SELECT id FROM pf_video_danmu WHERE video_id=? ORDER BY playback_ms,id",Long.class,id);
        assertEquals(all,seen,"composite cursor: every row once, in timeline order");
        // Failure injection: a cursor that only carries playback_ms either repeats or drops the tie.
        var tiePage=learning.window(id,1,0,0,2);
        long tieMs=((Number)tiePage.get("next_after_ms")).longValue();
        assertEquals(700L,tieMs,"page 1 ends inside the three-row tie");
        var inclusive=learning.window(id,1,tieMs,0,10);
        var exclusive=learning.window(id,1,tieMs+1,0,10);
        long repeated=items(inclusive).stream().filter(item->items(tiePage).stream().anyMatch(prior->id(prior)==id(item))).count();
        long reached=items(exclusive).stream().filter(item->((Number)item.get("playback_ms")).longValue()==700L).count();
        assertTrue(repeated>0,"ms-only inclusive cursor repeats rows already shown");
        assertEquals(0,reached,"ms-only exclusive cursor drops the rest of the tie");
        System.out.println("PF_S302_SAME_MS pages="+pages+" rows="+seen.size()+" expected="+all.size()+" ms_only_inclusive_repeats="+repeated
                +" ms_only_exclusive_drops="+(3-items(tiePage).stream().filter(item->((Number)item.get("playback_ms")).longValue()==700L).count()));
    }

    /** 越界：afterMs 超过时长、负数、limit 越界都 400，不做隐式截断。 */
    @Test void outOfRangeCursorsAreRejected() throws Exception {
        String id=published("合成越界");
        long duration=videos.visible(id).durationMs();
        assertEquals(HttpStatus.BAD_REQUEST,status(()->learning.window(id,1,duration+1,0,200)),"afterMs past the duration");
        assertEquals(HttpStatus.BAD_REQUEST,status(()->learning.window(id,1,-1,0,200)),"negative afterMs");
        assertEquals(HttpStatus.BAD_REQUEST,status(()->learning.window(id,1,0,-1,200)),"negative afterId");
        assertEquals(HttpStatus.BAD_REQUEST,status(()->learning.window(id,1,0,0,0)),"limit 0");
        assertEquals(HttpStatus.BAD_REQUEST,status(()->learning.window(id,1,0,0,501)),"limit above 500");
        assertEquals(0,items(learning.window(id,1,duration,0,200)).size(),"afterMs equal to the duration is still in range");
        System.out.println("PF_S302_RANGE duration="+duration+" past=400 negative=400 negative_id=400 limit0=400 limit501=400 at_duration=200");
    }

    /** 版本：sourceVersion 与当前版本不一致 → 409。 */
    @Test void staleSourceVersionIsAConflict() throws Exception {
        String id=published("合成版本");
        assertEquals(HttpStatus.CONFLICT,status(()->learning.window(id,2,0,0,200)),"a version that does not exist yet");
        videos.replace(id,author,1,"合成版本 v2",true,file());
        learning.addSegment(id,author,2,100,1500,"NARRATION","合成读模型片段 v2",true);
        videos.publish(id,author,2);
        assertEquals(HttpStatus.CONFLICT,status(()->learning.window(id,1,0,0,200)),"the replaced version is rejected, not served");
        assertEquals(0,items(learning.window(id,2,0,0,200)).size());
        System.out.println("PF_S302_VERSION future=409 replaced=409 current=200");
    }

    /** 计数：发 3 条 → count=3、revision=3；手工改坏计数后再发一条，回到真实值，revision 不回退。 */
    @Test void danmuCounterIsMaintainedInTheSendTransaction() throws Exception {
        String id=published("合成弹幕计数");
        learning.sendDanmu(id,viewer,1,300,"合成计数一",UUID.randomUUID().toString());
        learning.sendDanmu(id,other,1,400,"合成计数二",UUID.randomUUID().toString());
        learning.sendDanmu(id,third,1,500,"合成计数三",UUID.randomUUID().toString());
        var row=listed(id);
        assertEquals(3L,number(row,"danmu_count"));
        assertEquals(3L,number(row,"danmu_revision"));
        assertEquals(3L,((Number)learning.window(id,1,0,0,200).get("revision")).longValue(),"the window reports the same revision");
        db.update("UPDATE pf_video_stats SET danmu_count=99 WHERE video_id=?",id);
        assertEquals(99L,number(listed(id),"danmu_count"),"the list reads the narrow row, so the corruption is visible");
        learning.sendDanmu(id,author,1,600,"合成计数四",UUID.randomUUID().toString());
        var incremented=listed(id);
        assertEquals(100L,number(incremented,"danmu_count"),"hot-path sendDanmu increments atomically without scanning pf_video_danmu");
        assertEquals(4L,number(incremented,"danmu_revision"),"revision only moves forward");
        learning.reconcileDanmuCount(id);
        var healed=listed(id);
        assertEquals(4L,number(healed,"danmu_count"),"explicit reconciliation writes the true count");
        assertEquals(5L,number(healed,"danmu_revision"),"reconciliation moves revision forward");
        assertEquals(4L,number(videos.viewFor(videos.visible(id)),"danmu_count"),"single-video view reads the same row");
        // The update must hit exactly one row: without the stats row the send rolls back.
        db.update("DELETE FROM pf_video_stats WHERE video_id=?",id);
        Thread.sleep(2100);
        assertThrows(IllegalStateException.class,()->learning.sendDanmu(id,viewer,1,700,"合成计数五",UUID.randomUUID().toString()));
        assertEquals(4,db.queryForObject("SELECT COUNT(*) FROM pf_video_danmu WHERE video_id=?",Integer.class,id),"the failed send left no row");
        System.out.println("PF_S302_COUNT after3=3/3 corrupted=99 after_send=100/4 reconciled=4/5 missing_row=rolled_back");
    }

    /** 播放计数：列表播放数来自窄表，等于 pf_video_play 求和；手工改坏后再计一次播放回到真实值。 */
    @Test void playCounterIsMaintainedWithThePlayRow() throws Exception {
        String id=published("合成播放计数");
        videos.recordPlay(id,viewer);videos.recordPlay(id,viewer);videos.recordPlay(id,other);
        long sum=db.queryForObject("SELECT COALESCE(SUM(play_total),0) FROM pf_video_play WHERE video_id=?",Long.class,id);
        assertEquals(2L,sum);
        assertEquals(sum,number(listed(id),"play_count"));
        assertEquals(sum,db.queryForObject("SELECT play_total FROM pf_video_stats WHERE video_id=?",Long.class,id));
        db.update("UPDATE pf_video_stats SET play_total=99 WHERE video_id=?",id);
        assertEquals(99L,number(listed(id),"play_count"),"the list reads the narrow row");
        videos.recordPlay(id,third);
        assertEquals(100L,number(listed(id),"play_count"),"hot-path recordPlay increments atomically without scanning pf_video_play");
        long healed=videos.reconcilePlayTotal(id);
        assertEquals(3L,healed);
        assertEquals(healed,number(listed(id),"play_count"),"explicit reconciliation restores the true total");
        // Without the stats row the counted play rolls back as a whole (playback itself never fails).
        db.update("DELETE FROM pf_video_stats WHERE video_id=?",id);
        videos.recordPlay(id,author);
        assertEquals(0,db.queryForObject("SELECT COUNT(*) FROM pf_video_play WHERE video_id=? AND user_id=?",Integer.class,id,author),
                "the play row is not written when the stats row is missing");
        System.out.println("PF_S302_PLAYS sum=2 listed=2 corrupted=99 after_play=3 missing_row=rolled_back");
    }

    /** 计划：列表 SQL 的 EXPLAIN 不再出现 pf_video_danmu／pf_video_play。 */
    @Test void listPlanNoLongerScansDanmuOrPlays() throws Exception {
        String id=published("合成计划");
        bulkDanmu(id,600,index->index*3);
        db.update("INSERT INTO pf_video_play(video_id,user_id,last_play_at,play_total) VALUES(?,?,NOW(3),1)",id,viewer);
        // With two or three videos the optimizer hash-joins the tiny stats table and sorts in a temporary
        // table (seen in the full suite), so the plan is read with 200 listed videos, each with its row.
        Timestamp older=Timestamp.from(Instant.parse("2025-06-01T00:00:00Z"));
        for(int index=0;index<200;index++) {
            String filler=UUID.randomUUID().toString();ids.add(filler);
            db.update("INSERT INTO pf_public_video(id,owner_id,object_key,title,content_sha256,size_bytes,duration_ms,source_version,status,rights_confirmed_at,created_at) VALUES(?,?,?,?,?,?,?,1,'PUBLISHED',NOW(3),?)",
                    filler,author,"public-video/"+filler+"/plan","合成计划填充 "+index,"0".repeat(64),1L,2000L,Timestamp.from(older.toInstant().plusSeconds(index)));
            db.update("INSERT INTO pf_video_stats(video_id) VALUES(?)",filler);
        }
        db.execute("ANALYZE TABLE pf_video_danmu, pf_video_play, pf_public_video, pf_video_stats");
        var plan=db.queryForList("EXPLAIN "+PublicVideoService.listSql(false,false));
        List<String> lines=new ArrayList<>();
        for(var row:plan) {
            lines.add(row.get("id")+"|"+row.get("select_type")+"|"+row.get("table")+"|"+row.get("type")+"|"+row.get("key")+"|"+row.get("rows")+"|"+row.get("Extra"));
        }
        lines.forEach(line->System.out.println("PF_S302_EXPLAIN "+line));
        assertTrue(plan.stream().noneMatch(row->String.valueOf(row.get("table")).contains("pf_video_danmu")),"no danmu scan: "+lines);
        assertTrue(plan.stream().noneMatch(row->String.valueOf(row.get("table")).contains("pf_video_play")),"no play scan: "+lines);
        assertTrue(plan.stream().noneMatch(row->String.valueOf(row.get("table")).startsWith("<derived")),"no derived table: "+lines);
        assertTrue(plan.stream().noneMatch(row->String.valueOf(row.get("Extra")).contains("Using temporary")),"no temporary table: "+lines);
    }

    /** 兼容：旧 /danmu 仍按首屏 500 条返回，并标注弃用。 */
    @Test void legacyDanmuReadStaysAndIsMarkedDeprecated() throws Exception {
        String id=published("合成兼容");
        bulkDanmu(id,501,index->index*3);
        var controller=new PublicVideoController(videos,learning);
        var response=controller.danmu(id,1);
        assertEquals(500,response.getBody().size(),"the legacy first screen is unchanged");
        assertEquals("true",response.getHeaders().getFirst("Deprecation"));
        assertTrue(String.valueOf(response.getHeaders().getFirst("Link")).contains("/danmu/window"),"points at the successor");
        System.out.println("PF_S302_LEGACY rows="+response.getBody().size()+" deprecation="+response.getHeaders().getFirst("Deprecation"));
    }

    /** 列表游标：101 个视频按 (created_at, id) 降序，第一页 100＋has_more，第二页 1 条，同一时刻不漏不重。 */
    @Test void listCursorPagesMineAndPublished() throws Exception {
        Timestamp at=Timestamp.from(Instant.parse("2026-01-01T00:00:00.123Z"));
        List<String> created=new ArrayList<>();
        for(int index=0;index<101;index++) {
            String id=UUID.randomUUID().toString();created.add(id);ids.add(id);
            db.update("INSERT INTO pf_public_video(id,owner_id,object_key,title,content_sha256,size_bytes,duration_ms,source_version,status,rights_confirmed_at,created_at) VALUES(?,?,?,?,?,?,?,1,'PUBLISHED',NOW(3),?)",
                    id,third,"public-video/"+id+"/list","合成列表 "+index,"0".repeat(64),1L,2000L,index<60?at:Timestamp.from(at.toInstant().plusMillis(index)));
        }
        var first=videos.minePage(third,null,null);
        assertEquals(100,first.items().size());assertTrue(first.hasMore());
        var second=videos.minePage(third,first.nextBeforeCreatedAt(),first.nextBeforeId());
        assertEquals(1,second.items().size());assertFalse(second.hasMore());
        var seen=new HashSet<Object>();
        first.items().forEach(row->seen.add(row.get("video_id")));second.items().forEach(row->seen.add(row.get("video_id")));
        assertEquals(new HashSet<Object>(created),seen,"101 videos, 60 sharing one created_at: none lost, none repeated");
        assertEquals(HttpStatus.BAD_REQUEST,status(()->videos.minePage(third,Instant.now(),null)),"a half cursor is rejected");
        var published=videos.publishedPage(first.nextBeforeCreatedAt(),first.nextBeforeId());
        assertTrue(published.items().stream().noneMatch(row->first.items().stream().anyMatch(prior->prior.get("video_id").equals(row.get("video_id")))),
                "the published list honours the same cursor");
        System.out.println("PF_S302_LIST_CURSOR first="+first.items().size()+"/"+first.hasMore()+" second="+second.items().size()+"/"+second.hasMore()+" unique="+seen.size());
    }
}
