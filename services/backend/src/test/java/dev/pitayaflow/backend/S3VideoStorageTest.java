package dev.pitayaflow.backend;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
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

/** Real MySQL/MinIO test with three synthetic accounts and a generated MP4. */
@EnabledIfEnvironmentVariable(named="PF_S3_INTEGRATION",matches="1")
class S3VideoStorageTest {
    static JdbcTemplate db;
    static ObjectStore store;
    static PublicVideoService videos;
    static MediaService privateMedia;
    static VideoLearningService learning;
    static long author,viewer,other;
    static Path mp4,tempDir;
    static final List<String> ids=new ArrayList<>();
    static final List<String> privateIds=new ArrayList<>();
    static final List<String> orphanKeys=new ArrayList<>();
    static final List<String> crossIntentKeys=new ArrayList<>();
    static final String prefix="s3_"+UUID.randomUUID().toString().replace("-","").substring(0,10);
    @BeforeAll static void setup() throws Exception {
        var source=new DriverManagerDataSource(System.getenv().getOrDefault("PF_DB_URL","jdbc:mysql://127.0.0.1:33761/pitayaflow?useSSL=false&allowPublicKeyRetrieval=true&connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true"),
                "pf_s1",System.getenv("PF_DB_PASSWORD"));
        Flyway.configure().dataSource(source).load().migrate();
        db=new JdbcTemplate(source);
        var tx=new TransactionTemplate(new DataSourceTransactionManager(source));
        store=new ObjectStore(System.getenv().getOrDefault("PF_MINIO_ENDPOINT","http://127.0.0.1:19001"),
                System.getenv("PF_MINIO_ACCESS_KEY"),System.getenv("PF_MINIO_SECRET_KEY"),
                System.getenv().getOrDefault("PF_MINIO_BUCKET","pf-s1-private"));
        tempDir=Files.createTempDirectory("pf-s3-synthetic-");
        mp4=tempDir.resolve("synthetic.mp4");
        Process process=new ProcessBuilder("ffmpeg","-nostdin","-v","error","-f","lavfi","-i","color=c=blue:s=160x90:r=12:d=2",
                "-f","lavfi","-i","sine=frequency=440:duration=2","-c:v","mpeg4","-c:a","aac","-shortest","-y",mp4.toString())
                .redirectErrorStream(true).start();
        assertTrue(process.waitFor(20,java.util.concurrent.TimeUnit.SECONDS));
        assertEquals(0,process.exitValue(),new String(process.getInputStream().readAllBytes()));
        db.update("INSERT INTO pf_user(username,password_hash,role) VALUES(?,?,'USER')",prefix+"a","synthetic-test-only");
        db.update("INSERT INTO pf_user(username,password_hash,role) VALUES(?,?,'USER')",prefix+"b","synthetic-test-only");
        db.update("INSERT INTO pf_user(username,password_hash,role) VALUES(?,?,'USER')",prefix+"c","synthetic-test-only");
        author=db.queryForObject("SELECT id FROM pf_user WHERE username=?",Long.class,prefix+"a");
        viewer=db.queryForObject("SELECT id FROM pf_user WHERE username=?",Long.class,prefix+"b");
        other=db.queryForObject("SELECT id FROM pf_user WHERE username=?",Long.class,prefix+"c");
        videos=new PublicVideoService(db,store,new Probe(new ObjectMapper(),"ffprobe",12),
                new ProbeTempFiles(tempDir.resolve("probe").toString()),tx);
        privateMedia=new MediaService(db,store,new Probe(new ObjectMapper(),"ffprobe",12),tx,
                new ProbeTempFiles(tempDir.resolve("private-probe").toString()));
        learning=new VideoLearningService(db,videos,tx);
    }
    @AfterAll static void cleanup() throws Exception {
        if(db!=null){
            for(String id:privateIds)db.update("DELETE FROM pf_media WHERE id=?",id);
            for(String id:ids){
                db.update("DELETE FROM pf_video_danmu WHERE video_id=?",id);
                db.update("DELETE FROM pf_video_segment WHERE video_id=?",id);
                var keys=db.queryForList("SELECT object_key FROM pf_public_video WHERE id=?",String.class,id);
                db.update("DELETE FROM pf_public_video WHERE id=?",id);
                for(String key:keys)store.remove(key);
            }
            for(String key:db.queryForList("SELECT object_key FROM pf_video_retired_object WHERE object_key LIKE ?",String.class,"public-video/%")){
                if(ids.stream().anyMatch(id->key.startsWith("public-video/"+id+"/"))){store.remove(key);db.update("DELETE FROM pf_video_retired_object WHERE object_key=?",key);}
            }
            for(String key:orphanKeys){db.update("DELETE FROM pf_object_intent WHERE object_key=?",key);store.remove(key);}
            for(String key:crossIntentKeys){db.update("DELETE FROM pf_object_intent WHERE object_key=?",key);store.remove(key);}
            if(author>0)db.update("DELETE FROM pf_user WHERE id=?",author);
            if(viewer>0)db.update("DELETE FROM pf_user WHERE id=?",viewer);
            if(other>0)db.update("DELETE FROM pf_user WHERE id=?",other);
        }
        if(videos!=null)videos.stopHeartbeats();
        if(privateMedia!=null)privateMedia.stopHeartbeats();
        if(tempDir!=null)try(var paths=Files.walk(tempDir)){for(Path path:paths.sorted(java.util.Comparator.reverseOrder()).toList())Files.deleteIfExists(path);}
    }
    private MockMultipartFile file() throws Exception {return new MockMultipartFile("file","synthetic.mp4","video/mp4",Files.readAllBytes(mp4));}
    @Test void privateAndPublicReapersStayWithinTheirObjectNamespaces() throws Exception {
        String publicId=UUID.randomUUID().toString();ids.add(publicId);
        String referenced="public-video/"+publicId+"/pending";crossIntentKeys.add(referenced);
        String unreferenced="public-video/orphan/"+UUID.randomUUID();crossIntentKeys.add(unreferenced);
        String oldTombstone="public-video/tombstone/"+UUID.randomUUID();crossIntentKeys.add(oldTombstone);
        String privateOrphan="media/"+UUID.randomUUID();crossIntentKeys.add(privateOrphan);
        store.put(referenced,mp4);store.put(unreferenced,mp4);store.put(privateOrphan,mp4);
        db.update("INSERT INTO pf_public_video(id,owner_id,object_key,title,content_sha256,size_bytes,duration_ms,source_version,status,rights_confirmed_at) VALUES(?,?,?,?,?,?,?,1,'PUBLISHED',NOW(3))",
                publicId,author,referenced,"cross reaper synthetic","0".repeat(64),Files.size(mp4),2000L);
        db.update("INSERT INTO pf_object_intent(object_key,state,claim_token,lease_until) VALUES(?,'UPLOADING',?,DATE_SUB(NOW(3),INTERVAL 1 SECOND)),(?,'UPLOADING',?,DATE_SUB(NOW(3),INTERVAL 1 SECOND)),(?,'UPLOADING',?,DATE_SUB(NOW(3),INTERVAL 1 SECOND))",
                referenced,UUID.randomUUID().toString(),unreferenced,UUID.randomUUID().toString(),privateOrphan,UUID.randomUUID().toString());
        db.update("INSERT INTO pf_object_intent(object_key,state,removed_at,updated_at) VALUES(?,'REMOVED',DATE_SUB(NOW(3),INTERVAL 3 MINUTE),DATE_SUB(NOW(3),INTERVAL 3 MINUTE))",oldTombstone);

        privateMedia.reconcile();
        assertEquals("UPLOADING",db.queryForObject("SELECT state FROM pf_object_intent WHERE object_key=?",String.class,referenced));
        assertEquals("UPLOADING",db.queryForObject("SELECT state FROM pf_object_intent WHERE object_key=?",String.class,unreferenced));
        assertEquals("REMOVED",db.queryForObject("SELECT state FROM pf_object_intent WHERE object_key=?",String.class,oldTombstone));
        assertEquals("REMOVED",db.queryForObject("SELECT state FROM pf_object_intent WHERE object_key=?",String.class,privateOrphan));
        assertTrue(store.get(referenced).length>0);assertTrue(store.get(unreferenced).length>0);
        assertThrows(Exception.class,()->store.get(privateOrphan));

        privateMedia.reconcile(); // repeat must not claim either public key
        videos.reconcileObjectIntents();
        assertEquals(0,db.queryForObject("SELECT COUNT(*) FROM pf_object_intent WHERE object_key=?",Integer.class,referenced));
        assertTrue(store.get(referenced).length>0,"published reference survives both reapers");
        assertEquals("REMOVED",db.queryForObject("SELECT state FROM pf_object_intent WHERE object_key=?",String.class,unreferenced));
        assertThrows(Exception.class,()->store.get(unreferenced));
        assertEquals(0,db.queryForObject("SELECT COUNT(*) FROM pf_object_intent WHERE object_key=?",Integer.class,oldTombstone));
        videos.reconcileObjectIntents();
        privateMedia.reconcile();
        assertTrue(store.get(referenced).length>0);
    }
    @Test void authorPublishViewerDanmuQuestionReplaceWithdraw() throws Exception {
        String orphan="public-video/orphan/"+UUID.randomUUID();orphanKeys.add(orphan);
        String orphanToken=UUID.randomUUID().toString();store.put(orphan,mp4);
        db.update("INSERT INTO pf_object_intent(object_key,state,claim_token,lease_until) VALUES(?,'UPLOADING',?,DATE_SUB(NOW(3),INTERVAL 1 SECOND))",orphan,orphanToken);
        var failDeleteAck=new AtomicBoolean(true);
        var restartedForOrphan=new PublicVideoService(db,store,new Probe(new ObjectMapper(),"ffprobe",12),
                new ProbeTempFiles(tempDir.resolve("probe-orphan").toString()),new TransactionTemplate(new DataSourceTransactionManager(new DriverManagerDataSource(
                System.getenv().getOrDefault("PF_DB_URL","jdbc:mysql://127.0.0.1:33761/pitayaflow?useSSL=false&allowPublicKeyRetrieval=true&connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true"),"pf_s1",System.getenv("PF_DB_PASSWORD")))),
                key->{},key->{if(failDeleteAck.compareAndSet(true,false))throw new IllegalStateException("synthetic MinIO delete acknowledgement lost");});
        restartedForOrphan.reconcileObjectIntents();
        assertEquals("REAPING",db.queryForObject("SELECT state FROM pf_object_intent WHERE object_key=?",String.class,orphan));
        assertThrows(Exception.class,()->store.get(orphan),"object was deleted before simulated acknowledgement loss");
        restartedForOrphan.reconcileObjectIntents();
        assertEquals("REMOVED",db.queryForObject("SELECT state FROM pf_object_intent WHERE object_key=?",String.class,orphan));
        assertThrows(Exception.class,()->store.get(orphan));
        restartedForOrphan.stopHeartbeats();

        var lostAck=new PublicVideoService(db,store,new Probe(new ObjectMapper(),"ffprobe",12),new ProbeTempFiles(tempDir.resolve("probe-ack").toString()),
                new TransactionTemplate(new DataSourceTransactionManager(new DriverManagerDataSource(
                        System.getenv().getOrDefault("PF_DB_URL","jdbc:mysql://127.0.0.1:33761/pitayaflow?useSSL=false&allowPublicKeyRetrieval=true&connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true"),"pf_s1",System.getenv("PF_DB_PASSWORD")))),
                key->{throw new IllegalStateException("synthetic response acknowledgement lost after committed upload");});
        assertThrows(IllegalStateException.class,()->lostAck.upload(author,"lost ack synthetic",true,file()));
        String committedKey=db.queryForObject("SELECT object_key FROM pf_public_video WHERE title='lost ack synthetic' ORDER BY created_at DESC LIMIT 1",String.class);
        String committedId=db.queryForObject("SELECT id FROM pf_public_video WHERE object_key=?",String.class,committedKey);ids.add(committedId);
        assertEquals(0,db.queryForObject("SELECT COUNT(*) FROM pf_object_intent WHERE object_key=?",Integer.class,committedKey));
        assertTrue(store.get(committedKey).length>0);
        lostAck.reconcileObjectIntents();
        assertTrue(store.get(committedKey).length>0,"ack loss must not delete a committed reference");
        lostAck.stopHeartbeats();

        String privateId=UUID.randomUUID().toString();privateIds.add(privateId);
        db.update("INSERT INTO pf_media(id,owner_id,object_key,filename,content_sha256,size_bytes,kind,status,duration_ms) VALUES(?,?,?,?,?,1,'MP4','ACTIVE',2000)",
                privateId,author,"media/"+privateId,"private-interview.mp4","0".repeat(64));
        assertThrows(ApiError.class,()->videos.visible(privateId));
        assertThrows(ApiError.class,()->learning.sendDanmu(privateId,viewer,1,100,"not a public video",UUID.randomUUID().toString()));
        assertThrows(ApiError.class,()->learning.ask(privateId,1,"工作原理"));
        assertThrows(ApiError.class,()->videos.upload(author,"synthetic",false,file()));
        var created=videos.upload(author,"synthetic",true,file());
        String id=(String)created.get("video_id");ids.add(id);
        assertEquals(0,db.queryForObject("SELECT COUNT(*) FROM pf_object_intent WHERE object_key=?",Integer.class,
                db.queryForObject("SELECT object_key FROM pf_public_video WHERE id=?",String.class,id)));
        assertEquals("DRAFT",created.get("status"));
        assertThrows(ApiError.class,()->videos.visible(id));
        assertThrows(ApiError.class, () -> videos.publishedDetail(id));
        assertThrows(ApiError.class,()->videos.owned(id,viewer));
        assertThrows(ApiError.class,()->learning.addSegment(id,viewer,1,0,1000,"NARRATION","合成工作原理",true));
        assertThrows(ApiError.class,()->learning.addSegment(id,author,1,-1,1000,"NARRATION","合成工作原理",true));
        learning.addSegment(id,author,1,100,1500,"NARRATION","这段合成视频讲解工作原理",true);
        learning.addSegment(id,author,1,0,1000,"NARRATION","需要说明重试步骤",true);
        learning.addSegment(id,author,1,0,1000,"NARRATION","重试步骤：先保存草稿，然后重新提交",true);
        learning.addSegment(id,author,1,0,1000,"INTERACTION","观众认为点赞功能应该改变视频结论",true);
        videos.publish(id,author,1);
        assertEquals(1,videos.published().stream().filter(v->id.equals(v.get("video_id"))).count());
        assertEquals("PUBLISHED",videos.visible(id).status());
        var danmu=learning.sendDanmu(id,viewer,1,450,"这里讲得清楚",UUID.randomUUID().toString());
        assertEquals(450L,danmu.get("playback_ms"));
        assertThrows(ApiError.class,()->learning.sendDanmu(id,viewer,1,500,"太快了",UUID.randomUUID().toString()));
        assertThrows(ApiError.class,()->learning.sendDanmu(id,author,1,5000,"越界",UUID.randomUUID().toString()));
        assertEquals(1,learning.danmu(id,1).size());
        assertEquals(videos.viewFor(videos.visible(id)), videos.publishedDetail(id));
        var answer=learning.ask(id,1,"工作原理");
        assertEquals("SUPPORTED",answer.get("status"));
        @SuppressWarnings("unchecked") var evidence=(Map<String,Object>)answer.get("evidence");
        assertEquals("SYNTHETIC_SCRIPT",evidence.get("origin"));
        assertEquals(100L,evidence.get("start_ms"));
        assertEquals("UNANSWERABLE",learning.ask(id,1,"不存在的水果" ).get("status"));
        assertEquals("UNANSWERABLE",learning.ask(id,1,"为什么重试步骤").get("status"),"two-character overlap is not a reason answer");
        assertEquals("UNANSWERABLE",learning.ask(id,1,"点赞功能").get("status"),"interaction opinions are never video facts");
        assertEquals("SUPPORTED",learning.ask(id,1,"怎么重试步骤").get("status"),"explicit procedural evidence may support a how question");
        assertEquals("UNANSWERABLE",learning.ask(id,1,"重试").get("status"),"short common-word questions fail closed");
        assertThrows(ApiError.class,()->videos.withdraw(id,viewer,1));
        var replaced=videos.replace(id,author,1,"synthetic v2",true,file());
        assertEquals(2L,replaced.get("source_version"));
        assertEquals("DRAFT",replaced.get("status"));
        assertThrows(ApiError.class,()->learning.danmu(id,1));
        assertThrows(ApiError.class,()->videos.visible(id));
        assertThrows(ApiError.class, () -> videos.publishedDetail(id));
        learning.addSegment(id,author,2,0,1000,"VISUAL","新版合成画面说明",true);
        videos.publish(id,author,2);
        assertEquals("PUBLISHED",videos.visible(id).status());
        assertThrows(ApiError.class,()->learning.ask(id,1,"工作原理"));
        assertThrows(ApiError.class,()->learning.authorFeedback(id,author,1),"old source version is not reportable");
        assertEquals(0,learning.danmu(id,2).size());
        db.update("INSERT INTO pf_video_danmu(video_id,source_version,sender_id,playback_ms,text_content) VALUES(?,2,?,800,?),(?,2,?,1200,?),(?,2,?,1800,?),(?,2,?,1950,?)",
                id,viewer,"这里为什么这样？",id,viewer,"这里为什么这样？",id,other,"这里怎么操作？",id,author,"这段很清楚");
        var feedback=learning.authorFeedback(id,author,2);
        @SuppressWarnings("unchecked") var groups=(List<Map<String,Object>>)feedback.get("groups");
        assertEquals(1,groups.size());assertEquals(0L,groups.getFirst().get("start_ms"));assertEquals(2000L,groups.getFirst().get("end_ms"));
        assertEquals(3,groups.getFirst().get("question_count"));assertEquals(2,groups.getFirst().get("participant_count"));
        @SuppressWarnings("unchecked") var samples=(List<Map<String,Object>>)groups.getFirst().get("samples");
        assertEquals(2,samples.size());assertTrue(samples.stream().anyMatch(q->{long at=((Number)q.get("playback_ms")).longValue();return at>=800&&at<=1800&&q.containsKey("sent_at");}));
        assertThrows(ApiError.class,()->learning.authorFeedback(id,viewer,2));
        assertThrows(ApiError.class,()->learning.authorFeedback(id,other,2));
        videos.withdraw(id,author,2);
        assertThrows(ApiError.class,()->videos.visible(id));
        assertThrows(ApiError.class, () -> videos.publishedDetail(id));
        assertThrows(ApiError.class,()->learning.danmu(id,2));
        assertThrows(ApiError.class,()->learning.ask(id,2,"新版合成画面"));
        assertThrows(ApiError.class,()->learning.authorFeedback(id,author,2));
        assertThrows(ApiError.class,()->videos.replace(id,author,2,"reopen",true,file()));
        // A fresh service instance sees the same durable withdrawal and never reopens an old link.
        var reloaded=new PublicVideoService(db,store,new Probe(new ObjectMapper(),"ffprobe",12),
                new ProbeTempFiles(tempDir.resolve("probe2").toString()),
                new TransactionTemplate(new DataSourceTransactionManager(new DriverManagerDataSource(
                        System.getenv().getOrDefault("PF_DB_URL","jdbc:mysql://127.0.0.1:33761/pitayaflow?useSSL=false&allowPublicKeyRetrieval=true&connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true"),
                        "pf_s1",System.getenv("PF_DB_PASSWORD")))));
        assertThrows(ApiError.class,()->reloaded.visible(id));
        assertEquals("WITHDRAWN",reloaded.owned(id,author).status());
    }
}
