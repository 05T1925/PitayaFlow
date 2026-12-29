package dev.pitayaflow.backend;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.zaxxer.hikari.HikariDataSource;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.IntFunction;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * PF-S3-03 real MySQL/MinIO: idempotent danmu sends, the narrow rate row and the send path that no
 * longer locks the video row.
 *
 * <p>Each test covers one row of the S3-03 acceptance table; the printed
 * PF_S303 lines are the readings the report quotes. Sends go through {@link VideoLearningService} on a
 * pooled data source, so concurrent cases use real, separate MySQL connections. Failure injections
 * (dropping the unique key, removing the rate row, READ COMMITTED, moving the stats lock) are applied
 * from outside this class during fault-injection runs.
 */
@EnabledIfEnvironmentVariable(named="PF_S3_INTEGRATION",matches="1")
class DanmuWriteStorageTest {
    static HikariDataSource pool;
    static JdbcTemplate db;
    static DataSourceTransactionManager manager;
    static ObjectStore store;
    static PublicVideoService videos;
    static VideoLearningService learning;
    static long author;
    static final List<Long> senders=new ArrayList<>();
    static Path mp4,tempDir;
    static final List<String> ids=new ArrayList<>();
    static final String prefix="s303_"+UUID.randomUUID().toString().replace("-","").substring(0,10);
    /** Burst size of the publication-latency case; also the number of synthetic senders created. */
    static final int BURST=100,SENDERS=110;
    /** 发布不阻塞：a publication-side write may wait for at most one send's tail, not for the queue. */
    static final long BLOCK_BUDGET_MS=50;

    @BeforeAll static void setup() throws Exception {
        pool=new HikariDataSource();
        pool.setPoolName("pf-s303");
        pool.setJdbcUrl(System.getenv().getOrDefault("PF_DB_URL","jdbc:mysql://127.0.0.1:33761/pitayaflow?useSSL=false&allowPublicKeyRetrieval=true&connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true"));
        pool.setUsername("pf_s1");
        pool.setPassword(System.getenv("PF_DB_PASSWORD"));
        pool.setMaximumPoolSize(BURST+20);
        Flyway.configure().dataSource(pool).load().migrate();
        db=new JdbcTemplate(pool);
        manager=new DataSourceTransactionManager(pool);
        var tx=new TransactionTemplate(manager);
        store=new ObjectStore(System.getenv().getOrDefault("PF_MINIO_ENDPOINT","http://127.0.0.1:19001"),
                System.getenv("PF_MINIO_ACCESS_KEY"),System.getenv("PF_MINIO_SECRET_KEY"),
                System.getenv().getOrDefault("PF_MINIO_BUCKET","pf-s1-private"));
        tempDir=Files.createTempDirectory("pf-s303-synthetic-");
        mp4=tempDir.resolve("synthetic.mp4");
        Process process=new ProcessBuilder("ffmpeg","-nostdin","-v","error","-f","lavfi","-i","color=c=blue:s=160x90:r=12:d=2",
                "-f","lavfi","-i","sine=frequency=440:duration=2","-c:v","mpeg4","-c:a","aac","-shortest","-y",mp4.toString())
                .redirectErrorStream(true).start();
        assertTrue(process.waitFor(20,TimeUnit.SECONDS));
        assertEquals(0,process.exitValue(),new String(process.getInputStream().readAllBytes()));
        List<Object[]> users=new ArrayList<>();
        for(int index=0;index<=SENDERS;index++)users.add(new Object[]{prefix+"u"+index,"synthetic-test-only"});
        db.batchUpdate("INSERT INTO pf_user(username,password_hash,role) VALUES(?,?,'USER')",users);
        author=user(0);
        for(int index=1;index<=SENDERS;index++)senders.add(user(index));
        videos=new PublicVideoService(db,store,probe(),tempFiles(),tx);
        learning=new VideoLearningService(db,videos,tx);
        System.out.println("PF_S303_ENV mysql="+db.queryForObject("SELECT VERSION()",String.class)
                +" isolation="+tx.execute(status->db.queryForObject("SELECT @@transaction_isolation",String.class))
                +" lock_wait_timeout="+db.queryForObject("SELECT @@innodb_lock_wait_timeout",Long.class)
                +" max_connections="+db.queryForObject("SELECT @@max_connections",Long.class));
    }
    private static long user(int index) {return db.queryForObject("SELECT id FROM pf_user WHERE username=?",Long.class,prefix+"u"+index);}
    private static Probe probe() {return new Probe(new ObjectMapper(),"ffprobe",12);}
    private static ProbeTempFiles tempFiles() throws java.io.IOException {return new ProbeTempFiles(tempDir.resolve("probe").toString());}

    @AfterAll static void cleanup() throws Exception {
        if(db!=null) {
            boolean rateTable=db.queryForObject("SELECT COUNT(*) FROM information_schema.tables WHERE table_schema=DATABASE() AND table_name='pf_video_danmu_rate'",Integer.class)>0;
            for(String id:ids) {
                db.update("DELETE FROM pf_video_play WHERE video_id=?",id);
                db.update("DELETE FROM pf_video_danmu WHERE video_id=?",id);
                if(rateTable)db.update("DELETE FROM pf_video_danmu_rate WHERE video_id=?",id);
                db.update("DELETE FROM pf_video_segment WHERE video_id=?",id);
                for(String key:db.queryForList("SELECT object_key FROM pf_public_video WHERE id=?",String.class,id)) {
                    if(key.endsWith("/direct"))continue;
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
        if(pool!=null)pool.close();
        if(tempDir!=null)try(var paths=Files.walk(tempDir)) {
            for(Path path:paths.sorted(java.util.Comparator.reverseOrder()).toList())Files.deleteIfExists(path);
        }
    }

    private static MockMultipartFile file() throws Exception {return new MockMultipartFile("file","synthetic.mp4","video/mp4",Files.readAllBytes(mp4));}
    /** A real upload + segment + publish (about 2 s of synthetic video), so the stats row comes from the product path. */
    private static String published(String title) throws Exception {
        String id=(String)videos.upload(author,title,true,file()).get("video_id");ids.add(id);
        learning.addSegment(id,author,1,100,1500,"NARRATION","合成写入片段",true);
        videos.publish(id,author,1);
        return id;
    }
    /** A published 60 s row inserted directly (with its stats row): the latency rounds need many and never play them. */
    private static String direct(String title) {
        String id=UUID.randomUUID().toString();ids.add(id);
        db.update("INSERT INTO pf_public_video(id,owner_id,object_key,title,content_sha256,size_bytes,duration_ms,source_version,status,rights_confirmed_at) VALUES(?,?,?,?,?,?,?,1,'PUBLISHED',NOW(3))",
                id,author,"public-video/"+id+"/direct",title,"0".repeat(64),1L,60_000L);
        db.update("INSERT INTO pf_video_stats(video_id) VALUES(?)",id);
        return id;
    }

    /** One send as the API would answer it: 201 with the row id, or the error status. */
    record Outcome(int status,Long danmuId,String reason) {
        boolean created() {return status==201;}
        @Override public String toString() {return status+(danmuId==null?"":"#"+danmuId)+(reason==null?"":"("+reason+")");}
    }
    private static Outcome send(String video,long sender,long version,long at,String text,String eventId) {
        try {
            var body=learning.sendDanmu(video,sender,version,at,text,eventId);
            return new Outcome(201,((Number)body.get("danmu_id")).longValue(),null);
        } catch(ApiError error) {
            return new Outcome(error.getStatusCode().value(),null,error.getReason());
        } catch(RuntimeException error) {
            return new Outcome(500,null,error.getClass().getSimpleName()+": "+error.getMessage());
        }
    }
    private static String uuid() {return UUID.randomUUID().toString();}
    private static long rows(String video) {return db.queryForObject("SELECT COUNT(*) FROM pf_video_danmu WHERE video_id=?",Long.class,video);}
    private static long rows(String video,long version) {
        return db.queryForObject("SELECT COUNT(*) FROM pf_video_danmu WHERE video_id=? AND source_version=?",Long.class,video,version);
    }
    private static long rows(String video,long sender,String text) {
        return db.queryForObject("SELECT COUNT(*) FROM pf_video_danmu WHERE video_id=? AND sender_id=? AND text_content=?",Long.class,video,sender,text);
    }
    /** {danmu_count, danmu_revision} of the narrow stats row. */
    private static long[] stats(String video) {
        var row=db.queryForMap("SELECT danmu_count,danmu_revision FROM pf_video_stats WHERE video_id=?",video);
        return new long[]{((Number)row.get("danmu_count")).longValue(),((Number)row.get("danmu_revision")).longValue()};
    }
    /** Runs {@code parties} calls released together by one barrier, each on its own thread and connection. */
    private static List<Outcome> together(int parties,IntFunction<Outcome> call) throws Exception {
        ExecutorService executor=Executors.newFixedThreadPool(parties);
        try {
            var barrier=new CyclicBarrier(parties);
            List<Future<Outcome>> futures=new ArrayList<>();
            for(int index=0;index<parties;index++) {
                int party=index;
                futures.add(executor.submit(()->{barrier.await(30,TimeUnit.SECONDS);return call.apply(party);}));
            }
            List<Outcome> outcomes=new ArrayList<>();
            for(var future:futures)outcomes.add(future.get(120,TimeUnit.SECONDS));
            return outcomes;
        } finally {executor.shutdownNow();}
    }
    private static long percentile(List<Long> samples,int percent) {
        var sorted=samples.stream().sorted().toList();
        return sorted.get(Math.max(0,(int)Math.ceil(percent/100.0*sorted.size())-1));
    }

    /** 重投：同 ID 连发两次 → 1 行、同一 danmu_id、计数与 revision 不动；同 ID 换内容（文本／位置／版本）→ 409。 */
    @Test void sameEventIdReplaysTheOriginalRow() throws Exception {
        String id=published("合成重投");
        long sender=senders.get(0),neighbour=senders.get(1);
        String event=uuid();
        var first=send(id,sender,1,300,"合成重投一",event);
        long[] before=stats(id);
        var again=send(id,sender,1,300,"合成重投一",event);
        var padded=send(id,sender,1,300,"  合成重投一  ",event);
        long[] after=stats(id);
        var otherText=send(id,sender,1,300,"合成重投二",event);
        var otherTime=send(id,sender,1,301,"合成重投一",event);
        var otherVersion=send(id,sender,2,300,"合成重投一",event);
        var otherSender=send(id,neighbour,1,300,"合成重投一",event);
        System.out.println("PF_S303_REPLAY first="+first+" again="+again+" padded="+padded+" other_text="+otherText+" other_ms="+otherTime
                +" other_version="+otherVersion+" other_sender="+otherSender+" rows="+rows(id)
                +" stats_before="+before[0]+"/"+before[1]+" stats_after_replays="+after[0]+"/"+after[1]);
        assertEquals(201,first.status(),"first send");
        assertEquals(201,again.status(),"the same id and content is a replay, not a rate-limit hit");
        assertEquals(first.danmuId(),again.danmuId(),"a replay answers with the original row");
        assertEquals(201,padded.status(),"surrounding whitespace is not a different content");
        assertEquals(first.danmuId(),padded.danmuId());
        assertArrayEquals(before,after,"replays move neither danmu_count nor danmu_revision");
        assertEquals(409,otherText.status(),"same id, different text");
        assertEquals(409,otherTime.status(),"same id, different playback position");
        assertEquals(409,otherVersion.status(),"same id, different source version");
        assertEquals(201,otherSender.status(),"the id is scoped to its sender");
        assertNotEquals(first.danmuId(),otherSender.danmuId());
        assertEquals(1,rows(id,sender,"合成重投一"),"one row for the replayed id");
        assertEquals(2,rows(id),"the sender's row and the neighbour's row");
    }

    /** 并发重投：两个连接同时发同一 ID（10 轮）→ 每轮恰好 1 行，两次都是 2xx，指向同一 danmu_id（R4）。 */
    @Test void concurrentSameEventIdGivesOneRowAndTwoSuccesses() throws Exception {
        String id=published("合成并发重投");
        int rounds=10,bothCreated=0,sameRow=0,oneRow=0;
        List<String> readings=new ArrayList<>();
        for(int round=0;round<rounds;round++) {
            long sender=senders.get(10+round);
            String event=uuid(),text="合成并发重投 "+round;
            long at=200+round;
            var pair=together(2,party->send(id,sender,1,at,text,event));
            long stored=rows(id,sender,text);
            if(pair.get(0).created()&&pair.get(1).created())bothCreated++;
            if(pair.get(0).danmuId()!=null&&pair.get(0).danmuId().equals(pair.get(1).danmuId()))sameRow++;
            if(stored==1)oneRow++;
            readings.add(pair.get(0)+"|"+pair.get(1)+"|rows="+stored);
        }
        System.out.println("PF_S303_CONCURRENT_REPLAY rounds="+rounds+" both_2xx="+bothCreated+" same_danmu_id="+sameRow+" one_row="+oneRow+" detail="+readings);
        assertEquals(rounds,oneRow,"exactly one row per id");
        assertEquals(rounds,bothCreated,"both concurrent sends succeed (the loser of the rate row is a replay, not a 429)");
        assertEquals(rounds,sameRow,"both answers name the same row");
    }

    /**
     * 并发重投（唯一键兜底）：第二次的预查早于第一次提交，又因第一次卡在统计行上超过 2 秒而通过了限流行；
     * 这时只有唯一键能把它认成重放。统计行由测试连接持有（真实场景里是一笔慢的发送或计数）。
     */
    @Test void replayThatPassesTheRateRowIsCaughtByTheUniqueKey() throws Exception {
        String id=published("合成唯一键兜底");
        long sender=senders.get(30);
        String event=uuid(),text="合成唯一键兜底";
        ExecutorService executor=Executors.newFixedThreadPool(2);
        Outcome first,second;
        boolean firstWaited,secondWaited;
        long held;
        try(Connection holder=pool.getConnection()) {
            holder.setAutoCommit(false);
            try(var statement=holder.prepareStatement("SELECT danmu_revision FROM pf_video_stats WHERE video_id=? FOR UPDATE")) {
                statement.setString(1,id);
                statement.executeQuery().close();
            }
            long started=System.nanoTime();
            Future<Outcome> one=executor.submit(()->send(id,sender,1,400,text,event));
            Thread.sleep(500);
            Future<Outcome> two=executor.submit(()->send(id,sender,1,400,text,event));
            Thread.sleep(500);
            long elapsed=(System.nanoTime()-started)/1_000_000;
            if(elapsed<2_400)Thread.sleep(2_400-elapsed);
            firstWaited=!one.isDone();secondWaited=!two.isDone();
            held=(System.nanoTime()-started)/1_000_000;
            holder.commit();
            first=one.get(60,TimeUnit.SECONDS);second=two.get(60,TimeUnit.SECONDS);
        } finally {executor.shutdownNow();}
        long stored=rows(id,sender,text);
        System.out.println("PF_S303_UNIQUE_BACKSTOP stats_row_held_ms="+held+" first_waited="+firstWaited+" second_waited="+secondWaited
                +" first="+first+" second="+second+" rows="+stored);
        assertTrue(firstWaited&&secondWaited,"both sends were in flight while the stats row was held");
        assertEquals(1,stored,"one row for the id");
        assertEquals(201,first.status());
        assertEquals(201,second.status(),"the late twin is answered as a replay");
        assertEquals(first.danmuId(),second.danmuId());
    }

    /** 限流：不同 ID 1 秒内两次 → 第二次 429；2 秒后成功；同一时刻两条不同 ID → 恰好一条通过；别的发送者不受影响。 */
    @Test void rateLimitIsOneNarrowRowPerSenderAndVideo() throws Exception {
        String id=published("合成限流");
        long sender=senders.get(40),neighbour=senders.get(41);
        var first=send(id,sender,1,300,"合成限流一",uuid());
        var tooSoon=send(id,sender,1,310,"合成限流二",uuid());
        var neighbourSend=send(id,neighbour,1,315,"合成限流邻居",uuid());
        Thread.sleep(2_100);
        var later=send(id,sender,1,320,"合成限流三",uuid());
        Thread.sleep(2_100);
        var pair=together(2,party->send(id,sender,1,330+party,"合成限流并发 "+party,uuid()));
        long pairCreated=pair.stream().filter(Outcome::created).count();
        long pairLimited=pair.stream().filter(outcome->outcome.status()==429).count();
        System.out.println("PF_S303_RATE first="+first+" too_soon="+tooSoon+" neighbour="+neighbourSend+" after_2s="+later
                +" same_instant="+pair+" rows="+rows(id));
        assertEquals(201,first.status());
        assertEquals(429,tooSoon.status(),"a second id inside 2 s is limited");
        assertEquals(201,neighbourSend.status(),"the limit is per sender");
        assertEquals(201,later.status(),"after 2 s the sender may send again");
        assertEquals(1,pairCreated,"two ids at the same instant: exactly one passes");
        assertEquals(1,pairLimited);
        assertEquals(4,rows(id));
    }

    /** Parks the next armed transaction in beforeCommit: its row locks are held and its changes are not visible yet. */
    static final class GatedTransactions extends TransactionTemplate {
        final CountDownLatch parked=new CountDownLatch(1),release=new CountDownLatch(1);
        private final AtomicBoolean armed=new AtomicBoolean();
        GatedTransactions(PlatformTransactionManager manager) {super(manager);}
        void arm() {armed.set(true);}
        @Override public <T> T execute(TransactionCallback<T> action) {
            return super.execute(status->{
                if(armed.compareAndSet(true,false)) {
                    TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                        @Override public void beforeCommit(boolean readOnly) {
                            parked.countDown();
                            try {
                                if(!release.await(60,TimeUnit.SECONDS))throw new IllegalStateException("gate was not released");
                            } catch(InterruptedException interrupted) {
                                Thread.currentThread().interrupt();
                                throw new IllegalStateException(interrupted);
                            }
                        }
                    });
                }
                return action.doInTransaction(status);
            });
        }
    }

    /**
     * 版本竞态：替换版本的事务已改成 v2 但未提交时，按 v1 发送 → 不能落在 v1；替换提交后视频回到草稿，所以拒绝表现为 404。
     * 新版本发布后再按 v1 发送 → 409，按 v2 发送 → 落在 v2。
     */
    @Test void sendRacingAReplacementNeverLandsOnTheOldVersion() throws Exception {
        String id=published("合成版本竞态");
        var gate=new GatedTransactions(manager);
        var racing=new PublicVideoService(db,store,probe(),tempFiles(),gate);
        ExecutorService executor=Executors.newFixedThreadPool(2);
        Outcome raced;
        boolean sendWaited;
        try {
            gate.arm();
            Future<Object> replace=executor.submit(()->racing.replace(id,author,1,"合成版本竞态 v2",true,file()));
            assertTrue(gate.parked.await(60,TimeUnit.SECONDS),"the replacement holds the video row with v2 uncommitted");
            Future<Outcome> sent=executor.submit(()->send(id,senders.get(50),1,300,"合成竞态弹幕",uuid()));
            Thread.sleep(600);
            sendWaited=!sent.isDone();
            gate.release.countDown();
            replace.get(60,TimeUnit.SECONDS);
            raced=sent.get(60,TimeUnit.SECONDS);
        } finally {
            gate.release.countDown();
            executor.shutdownNow();
            racing.stopHeartbeats();
        }
        long onOld=rows(id,1),onNew=rows(id,2);
        learning.addSegment(id,author,2,100,1500,"NARRATION","合成 v2 片段",true);
        videos.publish(id,author,2);
        var stale=send(id,senders.get(51),1,300,"合成旧版本弹幕",uuid());
        var current=send(id,senders.get(52),2,300,"合成新版本弹幕",uuid());
        System.out.println("PF_S303_VERSION_RACE send_waited_on_replace="+sendWaited+" raced="+raced+" rows_v1="+onOld+" rows_v2_after_race="+onNew
                +" after_republish_v1="+stale+" after_republish_v2="+current+" rows_v2="+rows(id,2));
        assertEquals(0,onOld,"no danmu may land on the replaced version");
        assertTrue(raced.status()==404||raced.status()==409||(raced.created()&&onNew==1),"rejected, or on the new version: "+raced);
        assertEquals(409,stale.status(),"the old version of a republished video is a version conflict");
        assertEquals(201,current.status());
        assertEquals(1,rows(id,2));
        assertEquals(0,rows(id,1));
    }

    /**
     * 发布不阻塞：100 条并发弹幕进行中调用撤回（与发布、替换、改封面同为改视频行的发布侧写），记录 20 轮 P50／P95；
     * 对照组是没有弹幕时的 20 次撤回。
     */
    @Test void publicationWritesAreNotQueuedBehindDanmuSends() throws Exception {
        int rounds=20;
        List<Long> idle=new ArrayList<>(),busy=new ArrayList<>();
        for(int round=0;round<rounds;round++) {
            String id=direct("合成空闲撤回 "+round);
            long started=System.nanoTime();
            videos.withdraw(id,author,1);
            idle.add((System.nanoTime()-started)/1_000_000);
        }
        List<String> readings=new ArrayList<>();
        long created=0,missing=0,other=0;
        ExecutorService executor=Executors.newFixedThreadPool(BURST);
        try {
            for(int round=0;round<rounds;round++) {
                String id=direct("合成并发撤回 "+round);
                var start=new CountDownLatch(1);
                List<Future<Outcome>> sends=new ArrayList<>();
                for(int index=0;index<BURST;index++) {
                    long sender=senders.get(index);long at=index*10L;
                    sends.add(executor.submit(()->{start.await();return send(id,sender,1,at,"合成并发弹幕 "+at,uuid());}));
                }
                start.countDown();
                long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(10);
                while(rows(id)<10&&System.nanoTime()<deadline)Thread.sleep(1);
                long committedBefore=rows(id);
                long started=System.nanoTime();
                videos.withdraw(id,author,1);
                long waited=(System.nanoTime()-started)/1_000_000;
                busy.add(waited);
                int roundCreated=0;
                for(var future:sends) {
                    var outcome=future.get(120,TimeUnit.SECONDS);
                    if(outcome.created()) {
                        created++;roundCreated++;
                    } else if(outcome.status()==404) {
                        missing++;
                    } else {
                        other++;
                    }
                }
                readings.add(waited+"ms/before="+committedBefore+"/created="+roundCreated);
            }
        } finally {executor.shutdownNow();}
        System.out.println("PF_S303_PUBLISH_LATENCY rounds="+rounds+" burst="+BURST
                +" idle_p50="+percentile(idle,50)+" idle_p95="+percentile(idle,95)
                +" busy_p50="+percentile(busy,50)+" busy_p95="+percentile(busy,95)+" busy_max="+percentile(busy,100)
                +" sends_201="+created+" sends_404="+missing+" sends_other="+other);
        System.out.println("PF_S303_PUBLISH_LATENCY_ROUNDS idle="+idle+" busy="+readings);
        assertEquals(0,other,"every send is either stored or refused because the video was withdrawn");
        assertTrue(percentile(busy,95)<=percentile(idle,95)+BLOCK_BUDGET_MS,
                "withdraw P95 under 100 concurrent sends "+percentile(busy,95)+" ms vs idle "+percentile(idle,95)+" ms");
    }

    /** 兼容：不带 clientEventId（或不是 UUID）→ 400，不静默放行。 */
    @Test void missingOrMalformedEventIdIsRejected() throws Exception {
        String id=published("合成兼容");
        long sender=senders.get(60);
        var missing=send(id,sender,1,300,"合成无 ID",null);
        var blank=send(id,sender,1,300,"合成空 ID","");
        var malformed=send(id,sender,1,300,"合成坏 ID","not-a-uuid");
        System.out.println("PF_S303_COMPAT missing="+missing+" blank="+blank+" malformed="+malformed+" rows="+rows(id));
        assertEquals(400,missing.status(),"no clientEventId");
        assertEquals(400,blank.status(),"blank clientEventId");
        assertEquals(400,malformed.status(),"not a UUID");
        assertEquals(0,rows(id));
    }

    /**
     * 并发计数：20 个连接、20 个发送者各发 5 条（每轮同时放行，第三轮夹 20 次计播放）→ 100 行、danmu_count=100、
     * revision 恰好 +100；手工改坏计数后再发 1 条 → 回到真实值。
     */
    @Test void concurrentSendsKeepTheCounterExact() throws Exception {
        String id=published("合成并发计数");
        int writers=20,waves=5;
        long[] before=stats(id);
        List<Outcome> outcomes=new ArrayList<>();
        for(int wave=0;wave<waves;wave++) {
            if(wave>0)Thread.sleep(2_100);
            int round=wave;
            int parties=round==2?writers*2:writers;
            var results=together(parties,party->{
                if(party>=writers) {
                    videos.recordPlay(id,senders.get(90+party-writers));
                    return new Outcome(200,null,"play");
                }
                return send(id,senders.get(70+party),1,100+round*300+party,"合成并发计数 "+round+"-"+party,uuid());
            });
            outcomes.addAll(results.subList(0,writers));
        }
        long stored=rows(id);
        long[] after=stats(id);
        long plays=db.queryForObject("SELECT play_total FROM pf_video_stats WHERE video_id=?",Long.class,id);
        db.update("UPDATE pf_video_stats SET danmu_count=7 WHERE video_id=?",id);
        long[] corrupted=stats(id);
        var next=send(id,senders.get(65),1,1_900,"合成计数增量",uuid());
        long[] incremented=stats(id);
        learning.reconcileDanmuCount(id);
        long[] healed=stats(id);
        long createdCount=outcomes.stream().filter(Outcome::created).count();
        System.out.println("PF_S303_CONCURRENT_COUNT writers="+writers+" waves="+waves+" sends="+outcomes.size()+" created="+createdCount
                +" other="+outcomes.stream().filter(outcome->!outcome.created()).toList()
                +" rows="+stored+" count="+after[0]+" revision_delta="+(after[1]-before[1])+" play_total="+plays
                +" corrupted="+corrupted[0]+" next="+next+" inc_count="+incremented[0]
                +" healed_count="+healed[0]+" rows_after_heal="+rows(id)
                +" revision_delta_after_heal="+(healed[1]-before[1]));
        assertEquals(writers*waves,createdCount,"every send is accepted (2.1 s between one sender's sends)");
        assertEquals(100,stored);
        assertEquals(stored,after[0],"danmu_count equals the rows under concurrency");
        assertEquals(100,after[1]-before[1],"danmu_revision moved exactly once per accepted send");
        assertEquals(writers,plays,"interleaved counted plays are all kept");
        assertEquals(201,next.status());
        assertEquals(corrupted[0]+1,incremented[0],"hot-path send increments atomically without scanning pf_video_danmu");
        assertEquals(101,incremented[1]-before[1]);
        assertEquals(rows(id),healed[0],"explicit reconciliation restores the true count");
        assertEquals(102,healed[1]-before[1]);
        assertFalse(healed[0]==corrupted[0]);
    }
}
