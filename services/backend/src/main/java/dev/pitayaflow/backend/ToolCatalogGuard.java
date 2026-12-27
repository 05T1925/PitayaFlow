package dev.pitayaflow.backend;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.Set;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Startup guard for the generated tool catalog. The snapshot is produced at build time from the
 * real pf-tools registrations; this guard refuses to start when a tool the bridge needs
 * is not declared, when a SKILL tool has no declaring skill, or when the file is malformed.
 * Real registration admission also runs in the plugin itself (see pf-tools.mjs).
 */
@Component
final class ToolCatalogGuard {
    private static final Set<String> EXPOSURES=Set.of("GENERAL","SKILL");

    /**
     * PF-LV-12S: the required set is the scenario registry's tool set. The old default property listed
     * two literal names, so a new scenario needed this file edited as well.
     */
    @Autowired ToolCatalogGuard(ObjectMapper mapper,
            @Value("${pf.agent.contracts-dir:packages/contracts}") String directory) {
        this(mapper,Path.of(directory),String.join(",",new ScenarioRegistry(mapper,Path.of(directory)).all().stream()
                .map(ScenarioRegistry.Scenario::tool).toList()));
    }

    ToolCatalogGuard(ObjectMapper mapper,Path directory,String requiredTools) {
        try {
            JsonNode snapshot=mapper.readTree(Files.readString(directory.resolve("tool-catalog-snapshot.json"),StandardCharsets.UTF_8));
            JsonNode tools=snapshot.path("tools");
            if(!tools.isArray() || tools.isEmpty()) throw invalid("tool catalog snapshot has no tools");
            Set<String> names=new HashSet<>();
            for(JsonNode tool:tools) {
                String name=tool.path("name").asText();
                String exposure=tool.path("exposure").asText();
                if(name.isBlank()) throw invalid("tool catalog entry without a name");
                if(!names.add(name)) throw invalid("duplicate tool in catalog: "+name);
                if(!EXPOSURES.contains(exposure)) throw invalid("invalid exposure for tool "+name+": "+exposure);
                if("SKILL".equals(exposure) && tool.path("declaredBy").isEmpty()) throw invalid("business tool not declared by any skill: "+name);
            }
            JsonNode skills=snapshot.path("skills");
            skills.fields().forEachRemaining(skill->skill.getValue().path("tools").forEach(tool->{
                if(!names.contains(tool.asText())) throw invalid("skill "+skill.getKey()+" references unknown tool: "+tool.asText());
            }));
            for(String required:requiredTools.split(",")) {
                String name=required.trim();
                if(!name.isEmpty() && !names.contains(name)) throw invalid("TOOL_NOT_DECLARED: "+name);
            }
        } catch(IllegalStateException failure) {
            throw failure;
        } catch(Exception failure) {
            throw new IllegalStateException("TOOL_CATALOG_UNAVAILABLE",failure);
        }
    }

    private static IllegalStateException invalid(String message) {
        return new IllegalStateException("TOOL_CATALOG_INVALID: "+message);
    }
}
