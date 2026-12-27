package dev.pitayaflow.backend;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * PF-CONSISTENCY-01 E: a determinism claim has to name the path it was measured on.
 *
 * <p>PF-STATUS-01 reported 3/3 identical runs per fixture, but neither {@code c-determinism.md} nor
 * {@code docs/evals/review-status-01.json} recorded {@code outline_revision}, and neither fixture
 * carries an outline. Those runs therefore went through the {@code group==null} branch that
 * {@code AnswerStatus} no longer has: the status was read off the answer references the model
 * happened to cite. This test replays the same two fixtures on the outline path instead — groups
 * built from the fixture's own question ranges, nothing taken from a model — twice per fixture, and
 * records {@code outline_revision} with every status.
 *
 * <p>What it does not do: it does not re-run the Java/DSH chain (needs MySQL, MinIO and a provider
 * key), so tool calls, persistence and report shape are still only covered by the older evidence.
 */
class StatusOutlinePathTest {
    private static final ObjectMapper MAPPER=new ObjectMapper();
    private static final Path FIXTURES=Path.of("../../packages/contracts/fixtures");
    private static final Path EVAL=Path.of("../../docs/evals/review-status-01.json");

    @Test void negativeFixtureIsIdenticalOnTheOutlinePath() throws Exception {
        replay("negative","negative-interview.json");
    }

    @Test void semanticFixtureIsIdenticalOnTheOutlinePath() throws Exception {
        replay("semantic","semantic-interview.json");
    }

    private void replay(String key,String file) throws Exception {
        JsonNode fixture=MAPPER.readTree(Files.readString(FIXTURES.resolve(file)));
        List<Map<String,Object>> segments=segments(fixture);
        JsonNode groups=groups(fixture);
        assertEquals(fixture.path("questions").size(),groups.size(),key+".groups");
        List<String> first=deriveAll(groups,segments);
        List<String> second=deriveAll(groups,segments);
        assertEquals(first,second,key+": the same outline and transcript must derive the same statuses");
        List<String> historical=historicalStatuses(key);
        long same=0;
        List<String> differences=new ArrayList<>();
        for(int index=0;index<first.size();index++) {
            if(historical.size()<=index)break;
            if(historical.get(index).equals(first.get(index)))same++;
            else differences.add("Q"+(index+1)+" fallback="+historical.get(index)+" outline="+first.get(index));
        }
        System.out.println("PF_STATUS_PATH fixture="+key+" outline_revision=1 questions="+first.size()
                +" identical=true same_as_pf_status_01="+same+"/"+Math.min(historical.size(),first.size())
                +" differences="+(differences.isEmpty()?"none":String.join(",",differences)));
    }

    /** Two passes are the same code path twice; a difference would mean the derivation is not pure. */
    private static List<String> deriveAll(JsonNode groups,List<Map<String,Object>> segments) {
        Map<String,Map<String,Object>> byId=new LinkedHashMap<>();
        for(Map<String,Object> segment:segments)byId.put((String)segment.get("id"),segment);
        List<String> statuses=new ArrayList<>();
        for(JsonNode group:groups)statuses.add(AnswerStatus.derive(group,byId));
        return statuses;
    }

    /**
     * The outline the fixture itself describes: within each question's time range, the interviewer
     * segments are the question and the speaker's segments are the answer. No model output is read.
     */
    private static JsonNode groups(JsonNode fixture) {
        ArrayNode groups=MAPPER.createArrayNode();
        for(JsonNode question:fixture.path("questions")) {
            long start=question.path("start_ms").asLong(),end=question.path("end_ms").asLong();
            ArrayNode questions=MAPPER.createArrayNode(),answers=MAPPER.createArrayNode();
            for(JsonNode segment:fixture.path("segments")) {
                long at=segment.path("start_ms").asLong();
                if(at<start||at>end)continue;
                String role=segment.path("role").asText();
                if("INTERVIEWER".equals(role)) {
                    questions.add(segment.path("id").asText());
                } else if("ME".equals(role)) {
                    answers.add(segment.path("id").asText());
                }
            }
            ObjectNode group=MAPPER.createObjectNode();
            group.put("id","g-"+question.path("index").asInt());
            group.set("question_ids",questions);group.set("answer_ids",answers);groups.add(group);
        }
        return groups;
    }

    private static List<Map<String,Object>> segments(JsonNode fixture) {
        List<Map<String,Object>> segments=new ArrayList<>();
        for(JsonNode item:fixture.path("segments")) {
            Map<String,Object> segment=new LinkedHashMap<>();
            segment.put("id",item.path("id").asText());segment.put("role",item.path("role").asText());
            segment.put("text",item.path("text").asText());segments.add(segment);
        }
        return segments;
    }

    /** The statuses PF-STATUS-01 recorded for the first run of this fixture, which had no outline. */
    private static List<String> historicalStatuses(String key) throws Exception {
        List<String> statuses=new ArrayList<>();
        if(!Files.exists(EVAL))return statuses;
        JsonNode run=MAPPER.readTree(Files.readString(EVAL)).path("fixtures").path(key).path("runs").path(0);
        run.path("statuses").forEach(status->statuses.add(status.asText()));
        return statuses;
    }
}
