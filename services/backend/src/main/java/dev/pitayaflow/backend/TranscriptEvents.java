package dev.pitayaflow.backend;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/** Durable cursor events. Segments are provisional until the transcript job publishes. */
@Service
final class TranscriptEvents {
    private final JdbcTemplate db;private final TransactionTemplate tx;private final ObjectMapper mapper;
    TranscriptEvents(JdbcTemplate db,TransactionTemplate tx,ObjectMapper mapper){this.db=db;this.tx=tx;this.mapper=mapper;}
    void partial(JobLease.Claim claim,List<TranscriptService.Segment> segments){
        tx.executeWithoutResult(state->{
            var media=db.queryForList("SELECT status FROM pf_media WHERE object_key=? FOR UPDATE",claim.objectKey());
            var rows=db.queryForList("SELECT status,epoch,claim_token,cancel_requested FROM pf_job WHERE id=? FOR UPDATE",claim.taskId());
            if(rows.size()!=1||media.size()!=1)throw new IllegalStateException("transcript event task absent");var row=rows.getFirst();
            if(!"RUNNING".equals(row.get("status"))||!"ACTIVE".equals(media.getFirst().get("status"))||
                    ((Number)row.get("epoch")).longValue()!=claim.epoch()||!claim.token().equals(row.get("claim_token"))||yes(row.get("cancel_requested"))) {
                throw new IllegalStateException("transcript event claim stale");
            }
            long seq=db.queryForObject("SELECT COALESCE(MAX(seq),0) FROM pf_transcript_event WHERE job_id=?",Long.class,claim.taskId());
            for(var segment:segments){
                String json;try{json=mapper.writeValueAsString(segment);}catch(Exception error){throw new IllegalStateException(error);}
                db.update("INSERT INTO pf_transcript_event(job_id,seq,kind,start_ms,end_ms,payload_json) VALUES(?,?,'partial_segment',?,?,?)",
                        claim.taskId(),++seq,segment.startMs(),segment.endMs(),json);
            }
        });
    }
    void failure(JobLease.Claim claim,String code){
        try{long seq=db.queryForObject("SELECT COALESCE(MAX(seq),0)+1 FROM pf_transcript_event WHERE job_id=?",Long.class,claim.taskId());
            Long duration=db.queryForObject("SELECT m.duration_ms FROM pf_job j JOIN pf_media m ON m.id=j.media_id WHERE j.id=?",Long.class,claim.taskId());
            db.update("INSERT INTO pf_transcript_event(job_id,seq,kind,start_ms,end_ms,payload_json) VALUES(?,?,'failed_interval',0,?,?)",
                claim.taskId(),seq,duration==null?0:duration,"{\"code\":\""+code.replaceAll("[^A-Z0-9_]","")+"\"}");}
        catch(Exception ignored){/* terminal job failure remains authoritative */}
    }
    Map<String,Object> state(long owner,String mediaId,String taskId){
        var rows=db.queryForList("SELECT j.status,j.cancel_requested,m.status AS media_status FROM pf_job j JOIN pf_media m ON m.id=j.media_id WHERE j.id=? AND j.owner_id=? AND j.media_id=? AND j.operation='TRANSCRIBE'",taskId,owner,mediaId);
        if(rows.size()!=1||!"ACTIVE".equals(rows.getFirst().get("media_status")))throw ApiError.missing();return rows.getFirst();
    }
    List<Map<String,Object>> after(long owner,String mediaId,String taskId,long after){
        Map<String,Object> state=state(owner,mediaId,taskId);
        if(yes(state.get("cancel_requested"))||"CANCELLED".equals(state.get("status")))return List.of();
        return db.query("SELECT seq,kind,start_ms,end_ms,payload_json FROM pf_transcript_event WHERE job_id=? AND seq>? ORDER BY seq LIMIT 100",
                (rs,n)->{Map<String,Object> event=new LinkedHashMap<>();event.put("seq",rs.getLong(1));event.put("kind",rs.getString(2));
                    event.put("start_ms",rs.getObject(3));event.put("end_ms",rs.getObject(4));
                    try{event.put("payload",mapper.readTree(rs.getString(5)));}catch(Exception error){throw new IllegalStateException(error);}
                    return event;},taskId,after);
    }
    SseEmitter stream(long owner,String mediaId,String taskId,long after){
        state(owner,mediaId,taskId);SseEmitter emitter=new SseEmitter(40_000L);
        var closed=new java.util.concurrent.atomic.AtomicBoolean(false);
        emitter.onCompletion(()->closed.set(true));
        emitter.onTimeout(()->closed.set(true));
        emitter.onError(err->closed.set(true));
        Thread.startVirtualThread(()->{
            long cursor=after;long until=System.nanoTime()+35_000_000_000L;
            try{while(!closed.get()&&System.nanoTime()<until){
                var state=state(owner,mediaId,taskId);
                if(yes(state.get("cancel_requested"))||"CANCELLED".equals(state.get("status")))break;
                var events=afterForLiveState(taskId,cursor);
                if(!events.isEmpty()&&!isLiveOwnership(owner,mediaId,taskId))break;
                for(var event:events){
                    if(closed.get())break;
                    long seq=((Number)event.get("seq")).longValue();
                    emitter.send(SseEmitter.event().id(Long.toString(seq)).name((String)event.get("kind")).data(event));
                    cursor=seq;
                }
                if(closed.get())break;
                if(List.of("SUCCEEDED","FAILED","CANCELLED").contains(state.get("status"))){
                    emitter.send(SseEmitter.event().name("terminal").data(Map.of("status",state.get("status"),"after",cursor)));break;
                }
                Thread.sleep(400);
            }if(!closed.get())emitter.complete();}
            catch(Exception error){if(!closed.get())emitter.completeWithError(error);}
        });return emitter;
    }
    private List<Map<String,Object>> afterForLiveState(String taskId,long after){
        return db.query("SELECT seq,kind,start_ms,end_ms,payload_json FROM pf_transcript_event WHERE job_id=? AND seq>? ORDER BY seq LIMIT 100",
                (rs,n)->{Map<String,Object> event=new LinkedHashMap<>();event.put("seq",rs.getLong(1));event.put("kind",rs.getString(2));
                    event.put("start_ms",rs.getObject(3));event.put("end_ms",rs.getObject(4));
                    try{event.put("payload",mapper.readTree(rs.getString(5)));}catch(Exception error){throw new IllegalStateException(error);}
                    return event;},taskId,after);
    }
    /** Check live ownership in a single short JOIN query per batch; never hold DB locks across network I/O. */
    private boolean isLiveOwnership(long owner,String mediaId,String taskId){
        var rows=db.queryForList("SELECT j.status,j.cancel_requested,m.status AS media_status FROM pf_job j JOIN pf_media m ON m.id=j.media_id WHERE j.id=? AND j.owner_id=? AND j.media_id=? AND j.operation='TRANSCRIBE'",taskId,owner,mediaId);
        if(rows.size()!=1)return false;
        var row=rows.getFirst();
        return "ACTIVE".equals(row.get("media_status"))&&!yes(row.get("cancel_requested"))&&!"CANCELLED".equals(row.get("status"));
    }
    private static boolean yes(Object value){return Boolean.TRUE.equals(value)||value instanceof Number number&&number.intValue()==1;}
}
