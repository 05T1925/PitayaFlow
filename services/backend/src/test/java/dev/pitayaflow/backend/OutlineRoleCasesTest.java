package dev.pitayaflow.backend;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

/**
 * PF-MR2-06 A-2: which roles each outline position accepts, read from
 * {@code packages/contracts/outline-roles.json}. The same cases run in JS
 * ({@code apps/web/src/lib/outline-role-cases.test.js}); both sides must give the same verdict.
 */
class OutlineRoleCasesTest {
    private static final ObjectMapper MAPPER=new ObjectMapper();

    @Test void sharedOutlineRoleCasesGiveTheServerVerdict() throws Exception {
        JsonNode fixture=MAPPER.readTree(Files.readString(Path.of("../../packages/contracts/outline-role-cases.json")));
        Map<String,String> roles=new HashMap<>();
        for(JsonNode segment:fixture.path("segments"))roles.put(segment.path("id").asText(),segment.path("role").asText());
        var service=new QuestionReviewService(null,null,MAPPER,null,null,null,null,"fixed-dsh","success","review",true,0,300,
                new PolicySnapshots(null,MAPPER,"../../packages/contracts"),new ReviewDraftContract(MAPPER,"../../packages/contracts"));
        List<Executable> checks=new ArrayList<>();
        for(JsonNode item:fixture.path("cases")) {
            checks.add(()->{
                String name=item.path("name").asText();
                if(item.path("accepted").asBoolean()) {
                    assertDoesNotThrow(()->service.validateOutlineGroups(item.path("groups"),roles),name);
                    System.out.println("PF_OUTLINE_ROLE_CASE "+name+" accepted");
                    return;
                }
                var error=assertThrows(ApiError.class,()->service.validateOutlineGroups(item.path("groups"),roles),name);
                assertEquals(400,error.getStatusCode().value(),name);
                assertEquals(item.path("server_message").asText(),error.getReason(),name);
                System.out.println("PF_OUTLINE_ROLE_CASE "+name+" rejected "+error.getReason());
            });
        }
        assertAll("outline-role-cases",checks);
    }
}
