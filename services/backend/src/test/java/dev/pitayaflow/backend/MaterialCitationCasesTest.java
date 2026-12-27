package dev.pitayaflow.backend;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * PF-MR2-05 A: material citations are checked like transcript anchors.
 *
 * <p>The cases live in {@code packages/contracts/s2-review-cases.json#material_cases}; the JS gate
 * ({@code check-s2-review.mjs}) reads the same block for the structural half. A structure error
 * still voids the whole draft. A citation that names the wrong material, revision or hash, or
 * whose quote cannot be found in the material after removing whitespace and punctuation, is
 * dropped with a reason and only its question is degraded.
 */
class MaterialCitationCasesTest {
    private static final ObjectMapper MAPPER=new ObjectMapper();
    private static final QuestionReviewService.Observed OBSERVED=new QuestionReviewService.Observed("pf-scripted","pf-scripted",4);

    @Test void sharedMaterialCasesDropOnlyTheBadCitation() throws Exception {
        JsonNode fixture=MAPPER.readTree(Files.readString(Path.of("../../packages/contracts/s2-review-cases.json")));
        JsonNode block=fixture.path("material_cases"),material=block.path("material");
        List<Map<String,Object>> segments=new ArrayList<>();Set<String> served=new LinkedHashSet<>();
        for(JsonNode node:fixture.path("source").path("segments")) {
            Map<String,Object> segment=new LinkedHashMap<>();segment.put("id",node.path("id").asText());
            segment.put("start_ms",node.path("start_ms").asLong());segment.put("end_ms",node.path("end_ms").asLong());
            segment.put("text",node.path("text").asText());segment.put("role",node.path("role").asText());
            segments.add(segment);served.add(node.path("id").asText());
        }
        var materials=mock(MaterialService.class);
        Map<String,Object> stored=new LinkedHashMap<>();
        stored.put("material_id",material.path("material_id").asText());stored.put("revision",material.path("revision").asInt());
        stored.put("sha256",material.path("sha256").asText());stored.put("text",material.path("text").asText());
        stored.put("name",material.path("name").asText());stored.put("kind",material.path("kind").asText());
        when(materials.authorized(anyLong(),anyString(),any())).thenReturn(List.of(stored));
        var service=new QuestionReviewService(null,null,MAPPER,null,null,materials,null,"fixed-dsh","success","review",true,0,300,
                new PolicySnapshots(null,MAPPER,"../../packages/contracts"),new ReviewDraftContract(MAPPER,"../../packages/contracts"));
        var selection=new MaterialService.Selection(1,List.of(Map.of("material_id",material.path("material_id").asText(),
                "revision",material.path("revision").asInt(),"sha256",material.path("sha256").asText())));
        var input=new QuestionReviewService.Input("job","source-a",3,"sha",0,1,"outline","media",1,1,selection,List.of(),
                QuestionReviewService.RULE,QuestionReviewService.MODEL,QuestionReviewService.TOOL);
        // assertAll: a red run lists every case that disagrees, not just the first one.
        List<org.junit.jupiter.api.function.Executable> checks=new ArrayList<>();
        for(JsonNode item:block.path("cases")) {checks.add(()->{
            String name=item.path("name").asText();
            ObjectNode draft=block.path("draft").deepCopy();
            ObjectNode question=(ObjectNode)draft.path("questions").get(item.path("question").asInt());
            ArrayNode refs=(ArrayNode)question.path("material_background");
            ((ObjectNode)refs.get(0)).setAll((ObjectNode)item.path("patch"));
            if(item.has("append"))refs.add(item.path("append").deepCopy());
            if(item.has("repeat")) {
                JsonNode first=refs.get(0);refs.removeAll();
                for(int count=0;count<item.path("repeat").asInt();count++)refs.add(first.deepCopy());
            }
            if(item.has("replace"))question.set("material_background",item.path("replace").deepCopy());
            var context=new QuestionReviewService.DraftContext(segments,block.path("groups"),served,OBSERVED);
            if(!item.path("publish_valid").asBoolean()) {
                var error=assertThrows(IllegalStateException.class,()->service.validateDraft(input,draft,context),name);
                assertTrue(error.getMessage().contains(item.path("reason").asText()),name+": "+error.getMessage());
                System.out.println("PF_MATERIAL_CASE "+name+" rejected");
                return;
            }
            JsonNode report=service.validateDraft(input,draft,context);
            for(int index=0;index<report.path("questions").size();index++) {
                JsonNode out=report.path("questions").get(index);
                assertEquals(item.path("kept").get(index).asInt(),out.path("material_background").size(),name+".kept["+index+"]");
                List<String> reasons=new ArrayList<>();
                for(JsonNode note:report.path("degradations")) {
                    if(out.path("id").asText().equals(note.path("question_id").asText()))note.path("reasons").forEach(code->reasons.add(code.asText()));
                }
                List<String> expected=new ArrayList<>();item.path("reasons").get(index).forEach(code->expected.add(code.asText()));
                assertEquals(expected,reasons,name+".reasons["+index+"]");
            }
            // A dropped citation is never re-quoted from the material: the kept quotes are the draft's own.
            for(JsonNode kept:report.path("questions").get(0).path("material_background")) {
                assertEquals(material.path("sha256").asText(),kept.path("sha256").asText(),name+".kept sha256");
            }
            assertEquals(2,report.path("questions").size(),name+": the other question still publishes");
            System.out.println("PF_MATERIAL_CASE "+name+" published kept="+report.path("questions").get(0).path("material_background").size()
                    +"/"+report.path("questions").get(1).path("material_background").size());
        });}
        assertAll("material_cases",checks);
    }
}
