package dev.pitayaflow.backend;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.springframework.transaction.support.TransactionTemplate;

/** Real HTTP controller/service/optimistic-lock flow; only JDBC and transaction infrastructure are offline substitutes. */
class PracticeFlowTest {
    private static final ObjectMapper MAPPER=new ObjectMapper();

    @Test void twoPutsSucceedWithoutGenerationAndConflictsDoNotOverwrite() throws Exception {
        PracticeRows db=new PracticeRows();
        PlatformTransactionManager manager=mock(PlatformTransactionManager.class);
        when(manager.getTransaction(any())).thenAnswer(call->new SimpleTransactionStatus());
        MaterialService materials=mock(MaterialService.class);
        when(materials.matches(anyLong(),anyString(),any(),anyBoolean())).thenReturn(true);
        when(materials.matches(anyLong(),anyString(),any())).thenReturn(true);
        var practice=new PracticeService(db,new TransactionTemplate(manager),MAPPER,materials);
        AgentService bridge=mock(AgentService.class);
        var reviews=new QuestionReviewService(db,null,MAPPER,null,bridge,materials,practice,"fixed-dsh","success","review",true,0,300,
                new PolicySnapshots(null,MAPPER,"../../packages/contracts"),new ReviewDraftContract(MAPPER,"../../packages/contracts"));
        MockMvc mvc=MockMvcBuilders.standaloneSetup(new QuestionReviewController(reviews,practice)).build();
        mvc.perform(request("q-1",0,"Q1 text")).andExpect(status().isOk());
        assertTrue((Boolean)reviews.report(1,"media","task").get("stale"));
        mvc.perform(request("q-2",0,"Q2 text")).andExpect(status().isOk());
        assertEquals(true,reviews.report(1,"media","task").get("practice_editable"));
        assertEquals(2,db.answers.size());
        mvc.perform(request("q-1",0,"must not overwrite")).andExpect(status().isConflict());
        assertEquals(new Saved(1,1,1,"Q1 text"),db.answers.get("q-1"));
        db.sourceRevision=2;
        mvc.perform(request("q-2",1,"stale source")).andExpect(status().isConflict());
        assertEquals(new Saved(1,1,1,"Q2 text"),db.answers.get("q-2"));
        verifyNoInteractions(bridge);
        assertEquals(2,db.revisionInserts);
        System.out.println("PF_PRACTICE_FLOW q1=200 q2=200 old_revision=409 changed_source=409 model_jobs=0 revisions=2");
    }

    private static org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder request(String id,long revision,String text) {
        return put("/api/v1/media/media/review/task/practice/"+id).requestAttr("pf_user_id",1L)
                .contentType("application/json").content("{\"expected_revision\":"+revision+",\"text\":\""+text+"\"}");
    }

    private record Saved(long revision,long source,long outline,String text) {}

    private static final class PracticeRows extends JdbcTemplate {
        final Map<String,Saved> answers=new LinkedHashMap<>();
        long sourceRevision=1;
        int revisionInserts;

        @Override public List<Map<String,Object>> queryForList(String sql,Object... args) {
            if(sql.contains("FROM pf_media WHERE")) {
                assertArrayEquals(new Object[]{"media",1L},args);
                return List.of(Map.of("id","media"));
            }
            if(sql.contains("FROM pf_media m")) {
                return List.of(Map.of("source_id","source","current_revision",sourceRevision,"outline_revision",1L));
            }
            if(sql.contains("FROM pf_transcript_source s")) {
                return List.of(Map.of("current_revision",sourceRevision,"outline_revision",1L));
            }
            if(sql.contains("FROM pf_review_input i")) {
                Map<String,Object> input=new LinkedHashMap<>(Map.of("source_id","source","source_revision",1L,"source_sha256","sha",
                        "speaker_revision",1L,"outline_revision",1L,"outline_sha256","sha","selection_revision",0L,"materials_json","[]","practice_json","[]"));
                input.putAll(Map.of("rule_version",QuestionReviewService.RULE,"model_version",QuestionReviewService.MODEL,
                        "tool_version",QuestionReviewService.TOOL,"media_id","media","media_version",1L,"owner_id",1L));
                return List.of(input);
            }
            if(sql.contains("FROM pf_job j")) {
                Map<String,Object> report=new LinkedHashMap<>(Map.of("status","SUCCEEDED","source_revision",1L,"outline_revision",1L,
                        "selection_revision",0L,"materials_json","[]","result_json","{\"questions\":[{\"id\":\"q-1\"},{\"id\":\"q-2\"}]}"));
                report.put("result_created_at",null);
                return List.of(report);
            }
            if(sql.contains("FROM pf_practice_answer WHERE")) {
                Saved value=answers.get((String)args[1]);
                return value==null?List.of():List.of(Map.of("current_revision",value.revision(),"source_revision",value.source(),"outline_revision",value.outline()));
            }
            throw new AssertionError("unexpected read: "+sql);
        }

        @Override public <T> List<T> query(String sql,RowMapper<T> mapper,Object... args) {
            assertTrue(sql.contains("FROM pf_practice_answer p"),sql);
            List<T> result=new ArrayList<>();
            for(var entry:answers.entrySet()) {
                Saved saved=entry.getValue();
                if(saved.source()!=((Number)args[2]).longValue()||saved.outline()!=((Number)args[3]).longValue())continue;
                try {
                    ResultSet row=mock(ResultSet.class);
                    when(row.getString(1)).thenReturn(entry.getKey());
                    when(row.getLong(2)).thenReturn(saved.revision());
                    when(row.getString(3)).thenReturn(MaterialService.sha(saved.text()));
                    when(row.getString(4)).thenReturn(saved.text());
                    result.add(mapper.mapRow(row,result.size()));
                } catch(java.sql.SQLException error) {throw new IllegalStateException(error);}
            }
            return result;
        }

        @Override public int update(String sql,Object... args) {
            if(sql.startsWith("INSERT INTO pf_practice_answer(")) {
                answers.put((String)args[1],new Saved(1,((Number)args[3]).longValue(),((Number)args[4]).longValue(),""));
            } else if(sql.startsWith("UPDATE pf_practice_answer SET")) {
                answers.put((String)args[4],new Saved(((Number)args[0]).longValue(),((Number)args[1]).longValue(),((Number)args[2]).longValue(),""));
            } else if(sql.startsWith("INSERT INTO pf_practice_answer_revision")) {
                String id=(String)args[1];Saved saved=answers.get(id);
                answers.put(id,new Saved(saved.revision(),saved.source(),saved.outline(),(String)args[4]));
                revisionInserts++;
            } else throw new AssertionError("unexpected write/model job: "+sql);
            return 1;
        }
    }
}
