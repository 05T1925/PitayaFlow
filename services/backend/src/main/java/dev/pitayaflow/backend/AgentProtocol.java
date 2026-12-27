package dev.pitayaflow.backend;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Files;
import java.nio.file.Path;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/** Both runtimes read packages/contracts/s1-agent-protocol.json; this is its small common type vocabulary. */
@Component
final class AgentProtocol {
    private final JsonNode schema;
    /** PF-LV-12S: whether a mode carries the review-required fields is a registry fact. */
    private final ScenarioRegistry scenarios;
    AgentProtocol(ObjectMapper mapper,@Value("${pf.agent.contracts-dir:packages/contracts}") String directory) throws Exception {
        schema=mapper.readTree(Files.readString(Path.of(directory,"s1-agent-protocol.json")));
        scenarios=new ScenarioRegistry(mapper,Path.of(directory));
    }
    boolean valid(String kind,JsonNode value) {
        JsonNode section=schema.path(kind);
        if (section.isMissingNode() || !fields(value,section.path("required"))) return false;
        String mode=value.path("mode").asText();
        // PF-LV-12S: a protocol-bound scenario (the review) needs the review_required fields. An
        // unknown mode is not decided here; the scenario lookup classifies it as UNKNOWN_SCENARIO_MODE.
        if("run_spec".equals(kind) && scenarios.protocolBound(mode) && !fields(value,section.path("review_required")))return false;
        return !section.has("citation_required") || fields(value.path("citation"),section.path("citation_required"));
    }
    /** The tool a scenario for this policy operation must register; blank when the operation has none. */
    String toolForOperation(String operation) {return scenarios.toolForOperation(operation).orElse("");}
    boolean protocolBound(String mode) {return scenarios.protocolBound(mode);}
    private boolean fields(JsonNode value,JsonNode fields) {
        if (!value.isObject() || !fields.isObject()) return false;
        var entries=fields.fields();
        while(entries.hasNext()) {
            var item=entries.next();JsonNode field=value.path(item.getKey());
            boolean okay=switch(item.getValue().asText()) {
                case "string" -> field.isTextual() && !field.asText().isBlank();
                case "integer" -> field.isIntegralNumber() && field.canConvertToLong() && field.asLong()>=0 && field.asLong()<=9_007_199_254_740_991L;
                case "array" -> field.isArray();
                case "boolean" -> field.isBoolean();
                default -> field.isObject();
            };
            if(!okay) return false;
        }
        return true;
    }
}
