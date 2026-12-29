package dev.pitayaflow.backend;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * PF-MEDIA-03 real MySQL/MinIO test: cover generation, version binding, private-media isolation,
 * deduplicated play counting and one-query danmu aggregation.
 */
@EnabledIfEnvironmentVariable(named="PF_MEDIA_INTEGRATION",matches="1")
class PublicVideoMediaTest {
    static JdbcTemplate db;
    static ObjectStore store;
    static PublicVideoService videos;
    static PublicVideoService noCover;
    static MediaService privateMedia;
    static VideoLearningService learning;
    static long author,viewer,other;
    static Path mp4,wav,tempDir;
    static final List<String> ids=new ArrayList<>();
    static final List<String> privateIds=new ArrayList<>();
    static final List<String> objectKeys=new ArrayList<>();
    static final String prefix="media03_"+UUID.randomUUID().toString().replace("-","").substring(0,10);

    @BeforeAll static void setup() throws Exception {
        var source=new DriverManagerDataSource(System.getenv().getOrDefault("PF_DB_URL","jdbc:mysql://127.0.0.1:33761/pitayaflow?useSSL=false&allowPublicKeyRetrieval=true&connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true"),
                "pf_s1",System.getenv("PF_DB_PASSWORD"));
        Flyway.configure().dataSource(source).load().migrate();
        db=new JdbcTemplate(source);
        var tx=new TransactionTemplate(new DataSourceTransactionManager(source));
        store=new ObjectStore(System.getenv().getOrDefault("PF_MINIO_ENDPOINT","http://127.0.0.1:19001"),
                System.getenv("PF_MINIO_ACCESS_KEY"),System.getenv("PF_MINIO_SECRET_KEY"),
                System.getenv().getOrDefault("PF_MINIO_BUCKET","pf-s1-private"));
        var probe=new Probe(new ObjectMapper(),"ffprobe",12);
        var tempFiles=new ProbeTempFiles(Files.createTempDirectory("pf-media03-probe-").toString());
        videos=new PublicVideoService(db,store,probe,tempFiles,tx,key->{},key->{},new CoverFrames("ffmpeg",15));
        noCover=new PublicVideoService(db,store,probe,tempFiles,tx,key->{},key->{},CoverFrames.disabled());
        privateMedia=new MediaService(db,store,probe,tx,new ProbeTempFiles(Files.createTempDirectory("pf-media03-private-").toString()));
        learning=new VideoLearningService(db,videos,tx);
        tempDir=Files.createTempDirectory("pf-media03-synthetic-");
        mp4=tempDir.resolve("synthetic.mp4");
        wav=tempDir.resolve("synthetic.wav");
        render("ffmpeg","-nostdin","-v","error","-f","lavfi","-i","color=c=blue:s=160x90:r=12:d=2",
                "-f","lavfi","-i","sine=frequency=440:duration=2","-c:v","mpeg4","-c:a","aac","-shortest","-y",mp4.toString());
        render("ffmpeg","-nostdin","-v","error","-f","lavfi","-i","sine=frequency=440:duration=1","-ar","8000","-ac","1","-y",wav.toString());

        db.update("INSERT INTO pf_user(username,password_hash,role) VALUES(?,?,'USER')",prefix+"a","synthetic-test-only");
        db.update("INSERT INTO pf_user(username,password_hash,role) VALUES(?,?,'USER')",prefix+"b","synthetic-test-only");
        db.update("INSERT INTO pf_user(username,password_hash,role) VALUES(?,?,'USER')",prefix+"c","synthetic-test-only");
        author=db.queryForObject("SELECT id FROM pf_user WHERE username=?",Long.class,prefix+"a");
        viewer=db.queryForObject("SELECT id FROM pf_user WHERE username=?",Long.class,prefix+"b");
        other=db.queryForObject("SELECT id FROM pf_user WHERE username=?",Long.class,prefix+"c");
    }
    @AfterAll static void cleanup() throws Exception {
        if(db!=null){
            for(String id:ids){
                db.update("DELETE FROM pf_video_play WHERE video_id=?",id);
                db.update("DELETE FROM pf_video_danmu WHERE video_id=?",id);
                db.update("DELETE FROM pf_video_segment WHERE video_id=?",id);
                var keys=db.queryForList("SELECT object_key FROM pf_public_video WHERE id=?",String.class,id);
                for(String key:keys)objectKeys.add(key);
                db.update("DELETE FROM pf_public_video WHERE id=?",id);
            }
            for(String key:db.queryForList("SELECT object_key FROM pf_video_retired_object WHERE object_key LIKE ?",String.class,"public-video/%")){
                if(ids.stream().anyMatch(id->key.startsWith("public-video/"+id+"/"))){objectKeys.add(key);db.update("DELETE FROM pf_video_retired_object WHERE object_key=?",key);}
            }
            for(String id:privateIds){
                var keys=db.queryForList("SELECT object_key FROM pf_media WHERE id=?",String.class,id);
                db.update("DELETE FROM pf_media WHERE id=?",id);
                objectKeys.addAll(keys);
            }
            for(String key:objectKeys){try{store.remove(key);}catch(Exception cleanupError){/* best-effort test cleanup */}}
            for(long id:new long[]{author,viewer,other}) {
                if(id>0)db.update("DELETE FROM pf_user WHERE id=?",id);
            }
        }
        for(PublicVideoService service:new PublicVideoService[]{videos,noCover}) {
            if(service!=null)service.stopHeartbeats();
        }
        if(privateMedia!=null)privateMedia.stopHeartbeats();
        if(tempDir!=null)try(var paths=Files.walk(tempDir)){for(Path path:paths.sorted(java.util.Comparator.reverseOrder()).toList())Files.deleteIfExists(path);}
    }
    private static void render(String... command) throws Exception {
        Process process=new ProcessBuilder(command).redirectErrorStream(true).start();
        assertTrue(process.waitFor(30,java.util.concurrent.TimeUnit.SECONDS));
        assertEquals(0,process.exitValue(),new String(process.getInputStream().readAllBytes()));
    }
    private static MockMultipartFile videoFile() throws Exception {
        return new MockMultipartFile("file","synthetic.mp4","video/mp4",Files.readAllBytes(mp4));
    }
    private static Map<String,Object> listed(String id) {
        return videos.published().stream().filter(row->id.equals(row.get("video_id"))).findFirst().orElseThrow();
    }
    private static long number(Map<String,Object> row,String field) {
        return ((Number)row.get(field)).longValue();
    }
    private static long playTotal(String id,long user) {
        Long total=db.queryForObject("SELECT COALESCE(SUM(play_total),0) FROM pf_video_play WHERE video_id=? AND user_id=?",Long.class,id,user);
        return total==null?0:total;
    }

    @Test void coverIsGeneratedOnPublishBoundToTheSourceVersion() throws Exception {
        String id=(String)videos.upload(author,"合成封面测试",true,videoFile()).get("video_id");
        ids.add(id);
        learning.addSegment(id,author,1,100,1500,"NARRATION","合成讲解：用于封面抽帧",true);
        videos.publish(id,author,1);

        var published=videos.owned(id,author);
        assertEquals("PUBLISHED",published.status());
        assertNotNull(published.coverKey(),"publish must extract a cover for a public video");
        assertEquals(1L,published.coverVersion());
        assertTrue(published.coverKey().startsWith("public-video/"+id+"/cover/1"));

        byte[] cover=videos.coverBytes(videos.coverKey(id,1));
        assertTrue(cover.length>100,"cover should be a real JPEG, not a placeholder");
        assertEquals((byte)0xFF,cover[0]);assertEquals((byte)0xD8,cover[1]);assertEquals((byte)0xFF,cover[2]);

        var row=listed(id);
        assertEquals("/api/v1/videos/"+id+"/cover?sourceVersion=1",row.get("cover_url"));
        assertEquals(0L,number(row,"play_count"));
        assertEquals(0L,number(row,"danmu_count"));
        assertEquals(2000L,number(row,"duration_ms"));

        assertThrows(ApiError.class,()->videos.coverKey(id,2),"a stale source version must 404");
        videos.withdraw(id, author, 1);
        assertNull(videos.owned(id, author).view(0, 0, 0).get("cover_url"),
                "the creator list must not advertise a withdrawn cover");
        assertThrows(ApiError.class, () -> videos.coverKey(id, 1));
    }

    @Test void coverFollowsReplacementAndOldVersionDisappears() throws Exception {
        String id=(String)videos.upload(author,"合成封面替换测试",true,videoFile()).get("video_id");
        ids.add(id);
        learning.addSegment(id,author,1,100,1500,"NARRATION","旧版合成片段",true);
        videos.publish(id,author,1);
        assertNotNull(videos.owned(id,author).coverKey());

        videos.replace(id,author,1,"合成封面替换测试 v2",true,videoFile());
        learning.addSegment(id,author,2,100,1500,"NARRATION","新版合成片段",true);
        videos.publish(id,author,2);

        var current=videos.owned(id,author);
        assertEquals(2L,current.coverVersion());
        assertTrue(current.coverKey().endsWith("/cover/2"));
        assertThrows(ApiError.class,()->videos.coverKey(id,1),"version 1 cover must not be served after replacement");
        assertEquals(2L,number(listed(id),"source_version"));
    }

    @Test void failedExtractionDoesNotBlockPublishAndStaysNull() throws Exception {
        String id=(String)noCover.upload(author,"合成无封面测试",true,videoFile()).get("video_id");
        ids.add(id);
        learning.addSegment(id,author,1,100,1500,"NARRATION","无封面合成片段",true);
        noCover.publish(id,author,1);

        var published=noCover.owned(id,author);
        assertEquals("PUBLISHED",published.status(),"publish must succeed even when the cover fails");
        assertNull(published.coverKey());
        assertNull(listed(id).get("cover_url"));
    }

    @Test void privateMediaNeverGetsAPublicCover() throws Exception {
        int before=store.keys().size();
        String id=(String)privateMedia.upload(author,new MockMultipartFile("file","synthetic.wav","audio/wav",Files.readAllBytes(wav))).get("media_id");
        privateIds.add(id);
        assertEquals(before+1,store.keys().size(),"private upload stores exactly its own object");
        assertEquals(0,db.queryForObject("SELECT COUNT(*) FROM pf_public_video WHERE id=?",Integer.class,id));
        assertThrows(Exception.class,()->store.get("public-video/"+id+"/cover/1"),"private media must not produce a cover object");
    }

    @Test void playCountIsDeduplicatedPerUserInATenMinuteWindow() throws Exception {
        String id=(String)videos.upload(author,"合成播放计数测试",true,videoFile()).get("video_id");
        ids.add(id);
        learning.addSegment(id,author,1,100,1500,"NARRATION","播放计数合成片段",true);
        videos.publish(id,author,1);

        videos.recordPlay(id,viewer);
        videos.recordPlay(id,viewer);
        assertEquals(1L,playTotal(id,viewer),"two plays inside the window count once");
        assertEquals(1L,number(listed(id),"play_count"));

        videos.recordPlay(id,other);
        assertEquals(2L,number(listed(id),"play_count"),"a different user counts separately");

        db.update("UPDATE pf_video_play SET last_play_at=DATE_SUB(NOW(3),INTERVAL 11 MINUTE) WHERE video_id=? AND user_id=?",id,viewer);
        videos.recordPlay(id,viewer);
        assertEquals(2L,playTotal(id,viewer),"after the window the same user counts again");
        assertEquals(3L,number(listed(id),"play_count"));
    }

    @Test void danmuCountIsAggregatedInTheSameListQuery() throws Exception {
        String id=(String)videos.upload(author,"合成弹幕聚合测试",true,videoFile()).get("video_id");
        ids.add(id);
        learning.addSegment(id,author,1,100,1500,"NARRATION","弹幕聚合合成片段",true);
        videos.publish(id,author,1);

        learning.sendDanmu(id,author,1,500,"合成弹幕一",UUID.randomUUID().toString());
        learning.sendDanmu(id,viewer,1,600,"合成弹幕二",UUID.randomUUID().toString());
        var row=listed(id);
        assertEquals(2L,number(row,"danmu_count"));
        assertEquals(0L,number(row,"play_count"));
        assertEquals(2,db.queryForObject("SELECT COUNT(*) FROM pf_video_danmu WHERE video_id=?",Integer.class,id));
    }
}
