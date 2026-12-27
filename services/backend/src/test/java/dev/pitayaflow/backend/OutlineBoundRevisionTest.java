package dev.pitayaflow.backend;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * PF-CONFIRM-02 C without a database: {@code outline()} adds {@code bound_transcript_revision} and
 * leaves every existing field's meaning alone. The real-MySQL path is
 * {@code S102StorageTest#outlineReportsTheTranscriptRevisionItWasSavedAgainst}.
 */
class OutlineBoundRevisionTest {
    private static final ObjectMapper MAPPER=new ObjectMapper();

    private static QuestionReviewService service(JdbcTemplate db) {
        return new QuestionReviewService(db,null,MAPPER,null,null,null,null,"fixed","success","review",true,0,300,
                null,new ReviewDraftContract(MAPPER,"../../packages/contracts"));
    }

    private static JdbcTemplate current(long transcriptRevision,long outlineRevision) {
        JdbcTemplate db=mock(JdbcTemplate.class);
        when(db.queryForList(startsWith("SELECT m.content_version"),eq("media"),eq(7L))).thenReturn(List.of(Map.of(
                "source_id","source","current_revision",transcriptRevision,"outline_revision",outlineRevision)));
        return db;
    }

    @Test void aSavedOutlineNamesTheTranscriptRevisionItWasBoundTo() {
        JdbcTemplate db=current(3,1);
        when(db.queryForList(startsWith("SELECT transcript_revision FROM pf_review_outline_revision"),eq("source"),eq(1L)))
                .thenReturn(List.of(Map.of("transcript_revision",2L)));
        when(db.queryForList(startsWith("SELECT content_json FROM pf_review_outline_revision"),eq("source"),eq(1L)))
                .thenReturn(List.of(Map.of("content_json","{\"groups\":[{\"id\":\"q-1\",\"question_ids\":[\"a\"],\"answer_ids\":[]}]}")));
        Map<String,Object> outline=service(db).outline(7L,"media");
        assertEquals(2L,((Number)outline.get("bound_transcript_revision")).longValue());
        assertEquals(3L,((Number)outline.get("transcript_revision")).longValue(),"existing field keeps meaning: the current revision");
        assertEquals(1L,((Number)outline.get("revision")).longValue());
        assertEquals("source",outline.get("source_id"));
        assertEquals(1,((JsonNode)outline.get("groups")).size());
        assertEquals(java.util.Set.of("source_id","revision","transcript_revision","bound_transcript_revision","groups"),outline.keySet());
    }

    @Test void noOutlineMeansBoundRevisionZeroWithoutReadingRevisions() {
        JdbcTemplate db=current(2,0);
        Map<String,Object> outline=service(db).outline(7L,"media");
        assertEquals(0L,((Number)outline.get("bound_transcript_revision")).longValue());
        assertEquals(2L,((Number)outline.get("transcript_revision")).longValue());
        assertEquals(0,((JsonNode)outline.get("groups")).size());
        verify(db).queryForList(startsWith("SELECT m.content_version"),eq("media"),eq(7L));
        verifyNoMoreInteractions(db);
    }

    @Test void aMissingRevisionRowIsNotReportedAsBound() {
        JdbcTemplate db=current(2,4);
        when(db.queryForList(startsWith("SELECT transcript_revision FROM pf_review_outline_revision"),eq("source"),eq(4L))).thenReturn(List.of());
        assertEquals(404,assertThrows(ApiError.class,()->service(db).outline(7L,"media")).getStatusCode().value());
    }
}
