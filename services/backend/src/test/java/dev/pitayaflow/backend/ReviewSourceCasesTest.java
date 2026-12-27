package dev.pitayaflow.backend;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class ReviewSourceCasesTest {
    private static final ObjectMapper MAPPER=new ObjectMapper();
    @Test void metadataComesFromTheReportBoundRevisionNotTheCurrentRevision() {
        var db=mock(org.springframework.jdbc.core.JdbcTemplate.class);
        when(db.queryForList(anyString(),eq("source"),eq(3L))).thenReturn(List.of(Map.of("origin","HUMAN","provider","deepgram","model","nova-3",
                "parameters_json","{\"adapter_version\":\"deepgram-prerecorded-v1\"}")));
        var service=new QuestionReviewService(db,null,MAPPER,null,null,null,null,"fixed","success","review",true,0,300,
                null,new ReviewDraftContract(MAPPER,"../../packages/contracts"));
        JsonNode metadata=service.transcriptMetadata(new QuestionReviewService.Input("task","source",3,"sha",1,1,"outline","media",1,1));
        assertEquals("HUMAN",metadata.path("origin").asText());
        assertEquals("deepgram",metadata.path("provider").asText());
        assertEquals("deepgram-prerecorded-v1",metadata.path("adapter").asText());
        verify(db).queryForList(contains("WHERE source_id=? AND revision=?"),eq("source"),eq(3L));
        verifyNoMoreInteractions(db);
    }
    @Test void sharedSourcesPersistAndExportWithoutInferringAudio() throws Exception {
        Path out=Path.of(System.getProperty("pf.mr2.evidence","target/mr2-evidence"));
        JsonNode cases=MAPPER.readTree(Files.readString(Path.of("../../packages/contracts/review-provenance-cases.json")));
        // Frozen from PF-PRACTICE-01 green/validated-report.json at d019801; never read another batch's evidence at test time.
        JsonNode base=MAPPER.readTree(Files.readString(Path.of("src/test/resources/review-source-base-report.json")));
        for(JsonNode item:cases.path("cases")) {
            ObjectNode report=base.deepCopy();
            if(item.has("legacy"))report=item.path("legacy").deepCopy();
            else ReviewProvenance.attach(MAPPER,report,new QuestionReviewService.Input("task","source",3,"sha",1,1,"outline","media",1,1),
                    new QuestionReviewService.Observed(item.path("provider").asText(),item.path("model").asText(),2,
                            item.path("response_model").asText(),item.path("usage")),item.path("metadata"));
            String stored=MAPPER.writeValueAsString(report);
            JsonNode persisted=MAPPER.readTree(stored);
            String exported=QuestionReviewService.exportBody("media","task",persisted,false,null);
            for(JsonNode expected:item.path("contains"))assertTrue(exported.contains(expected.asText()),item.path("name").asText()+": "+expected);
            assertTrue(exported.contains(item.path("disclosure").asText()),exported);
            assertEquals(stored,persisted.toString(),"compatibility rendering must not mutate a stored report");
            Files.createDirectories(out);
            Files.writeString(out.resolve(item.path("name").asText()+".json"),stored+"\n");
            Files.writeString(out.resolve(item.path("name").asText()+".txt"),exported);
        }
    }
}
