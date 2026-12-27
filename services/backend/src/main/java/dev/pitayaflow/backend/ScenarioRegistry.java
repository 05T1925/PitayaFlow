package dev.pitayaflow.backend;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * PF-LV-12S C: the Java half of {@code packages/contracts/scenarios.json}.
 *
 * <p>Before this class the backend decided "is this the review?" by comparing mode strings, wrote
 * the review execution snapshot only for the literal {@code REVIEW} operation, and asserted two
 * hard-coded tool names. All of those now come from the same file the Node side reads.
 *
 * <p>Construction validates the file and refuses to start on: a scenario without exactly one tool,
 * two scenarios sharing a mode, a missing prompt, a protocol manifest whose hashes do not match the
 * files, or (via {@link #validateOperations}) a policy operation the snapshot layer cannot map.
 */
@Component
final class ScenarioRegistry {
    /** One registry entry; the field set mirrors scenarios.json. */
    record Scenario(String id,List<String> modes,String tool,String toolEndpoint,List<String> toolParameters,
                    String prompt,String policyOperation,String protocolManifest,boolean requestGuard) {
        boolean protocolBound() {return protocolManifest!=null;}
    }

    private final List<Scenario> scenarios;

    @Autowired ScenarioRegistry(ObjectMapper mapper,@Value("${pf.agent.contracts-dir:packages/contracts}") String directory) {
        this(mapper,Path.of(directory));
    }

    ScenarioRegistry(ObjectMapper mapper,Path root) {
        this(mapper,root,root.resolve("scenarios.json"));
    }

    ScenarioRegistry(ObjectMapper mapper,Path root,Path file) {
        try {
            this.scenarios=List.copyOf(load(mapper,root,file));
        } catch(IllegalStateException failure) {
            throw failure;
        } catch(Exception failure) {
            throw new IllegalStateException("SCENARIO_REGISTRY_INVALID: cannot read "+file,failure);
        }
    }

    List<Scenario> all() {return scenarios;}

    /** The one scenario that declares {@code mode}. Unknown modes are classified; there is no default. */
    Scenario scenarioForMode(String mode) {
        if(mode==null||mode.isBlank()) throw new IllegalStateException("UNKNOWN_SCENARIO_MODE: empty mode");
        for(Scenario scenario:scenarios) {if(scenario.modes().contains(mode))return scenario;}
        throw new IllegalStateException("UNKNOWN_SCENARIO_MODE: no scenario declares mode "+mode);
    }

    /** Whether the mode's scenario produces a protocol-bound draft (today: the review). */
    boolean protocolBound(String mode) {
        if(mode==null||mode.isBlank()) return false;
        return scenarioForMode(mode).protocolBound();
    }

    /** A mode whose name ends in {@code live} uses the real provider; this is the only naming rule. */
    boolean liveMode(String mode) {return liveModeName(mode);}

    /** Same rule for callers that hold only a configured mode string (constructor-time checks). */
    static boolean liveModeName(String mode) {
        return mode!=null&&(mode.equals("live")||mode.endsWith("-live"));
    }

    /** The tool a scenario for this policy operation must register; empty for operations without one. */
    Optional<String> toolForOperation(String operation) {
        if(operation==null) return Optional.empty();
        for(Scenario scenario:scenarios) {if(operation.equals(scenario.policyOperation()))return Optional.of(scenario.tool());}
        return Optional.empty();
    }

    /** Every declared policy operation must have an execution strategy; the map lives in PolicySnapshots. */
    void validateOperations(Set<String> mapped) {
        List<String> problems=new ArrayList<>();
        for(Scenario scenario:scenarios) {
            if(!mapped.contains(scenario.policyOperation())) {
                problems.add(scenario.id()+" declares policy_operation "+scenario.policyOperation()+" with no execution strategy");
            }
        }
        if(!problems.isEmpty()){throw new IllegalStateException("SCENARIO_REGISTRY_INVALID: "+String.join("; ",problems));}
    }

    private static List<Scenario> load(ObjectMapper mapper,Path root,Path file) throws Exception {
        if(!Files.isRegularFile(file)) throw new IllegalStateException("SCENARIO_REGISTRY_INVALID: "+file+" does not exist");
        JsonNode registry=mapper.readTree(Files.readString(file,StandardCharsets.UTF_8));
        if(!registry.path("version").isTextual()||registry.path("version").asText().isBlank()) {
            throw new IllegalStateException("SCENARIO_REGISTRY_INVALID: registry.version is required");
        }
        JsonNode entries=registry.path("scenarios");
        if(!entries.isArray()||entries.isEmpty()) throw new IllegalStateException("SCENARIO_REGISTRY_INVALID: registry.scenarios must be a non-empty array");
        List<String> problems=new ArrayList<>();
        List<Scenario> parsed=new ArrayList<>();
        Set<String> ids=new HashSet<>();
        Map<String,String> modeOwners=new LinkedHashMap<>();
        for(int index=0;index<entries.size();index++) {
            JsonNode entry=entries.get(index);
            String id=entry.path("id").asText("");
            String label=id.isBlank()?"scenarios["+index+"]":id;
            if(id.isBlank()){problems.add("every scenario needs a non-blank id");}
            else if(!ids.add(id)){problems.add("duplicate scenario id: "+id);}

            List<String> modes=new ArrayList<>();
            JsonNode modeNodes=entry.path("modes");
            if(!modeNodes.isArray()||modeNodes.isEmpty()){problems.add(label+" must declare at least one non-blank mode");}
            else {
                for(JsonNode mode:modeNodes) {
                    String value=mode.asText("");
                    if(value.isBlank()) {problems.add(label+" has a blank mode"); continue;}
                    String owner=modeOwners.putIfAbsent(value,label);
                    if(owner!=null) problems.add("mode "+value+" is declared by both "+owner+" and "+label);
                    modes.add(value);
                }
            }

            // "Exactly one tool": a string, not a list; a list of two is the failure this rule names.
            JsonNode tool=entry.path("tool");
            if(!tool.isTextual()||tool.asText().isBlank()) {
                problems.add(label+" must declare exactly 1 tool (got "+(tool.isArray()?tool.size()+" tools":tool.getNodeType().name().toLowerCase())+")");
            }
            String endpoint=entry.path("tool_endpoint").asText("");
            if(endpoint.isBlank()||endpoint.startsWith("/")) problems.add(label+" needs a relative tool_endpoint");
            String operation=entry.path("policy_operation").asText("");
            if(operation.isBlank()) problems.add(label+" needs policy_operation");
            if(!entry.path("request_guard").isBoolean()) problems.add(label+" needs a boolean request_guard");
            String description=entry.path("tool_description").asText("");
            if(description.isBlank()) problems.add(label+" needs tool_description");

            List<String> parameters=new ArrayList<>();
            JsonNode parameterNodes=entry.path("tool_parameters");
            if(!parameterNodes.isArray()) problems.add(label+" needs a tool_parameters array");
            else {
                for(JsonNode parameter:parameterNodes) {
                    String name=parameter.path("name").asText("");
                    if(name.isBlank()) {problems.add(label+" has a tool parameter without a name"); continue;}
                    if(parameter.has("required")&&!parameter.path("required").isBoolean()){problems.add(label+" parameter "+name+" has a non-boolean required");}
                    parameters.add(name);
                }
            }

            String prompt=entry.path("prompt").asText("");
            if(prompt.isBlank()){problems.add(label+" needs a prompt file");}
            else if(!Files.isRegularFile(root.resolve(prompt))){problems.add(label+" prompt file does not exist: "+prompt);}

            String manifest=entry.hasNonNull("protocol_manifest")?entry.path("protocol_manifest").asText(""):null;
            if(manifest!=null&&manifest.isBlank()){problems.add(label+" protocol_manifest must be null or a file name");}
            else if(manifest!=null){problems.addAll(manifestProblems(root,manifest).stream().map(problem->label+": "+problem).toList());}

            parsed.add(new Scenario(id,List.copyOf(modes),tool.asText(""),endpoint,List.copyOf(parameters),prompt,operation,manifest,
                    entry.path("request_guard").asBoolean(false)));
        }
        if(!problems.isEmpty()) throw new IllegalStateException("SCENARIO_REGISTRY_INVALID: "+String.join("; ",problems));
        return parsed;
    }

    /** The manifest pins an absolute sha256 per surface file; a drifted file is a refused startup. */
    private static List<String> manifestProblems(Path root,String manifestName) {
        Path manifestPath=root.resolve(manifestName);
        List<String> problems=new ArrayList<>();
        if(!Files.isRegularFile(manifestPath)) {problems.add("manifest "+manifestName+" does not exist");return problems;}
        JsonNode manifest;
        try {
            manifest=new ObjectMapper().readTree(Files.readString(manifestPath,StandardCharsets.UTF_8));
        } catch(Exception failure) {
            problems.add("manifest "+manifestName+" is not JSON");return problems;
        }
        JsonNode surface=manifest.path("surface");
        if(!surface.isObject()||surface.isEmpty()) {problems.add("manifest "+manifestName+" has no surface map");return problems;}
        surface.fields().forEachRemaining(entry->{
            String key=entry.getKey();
            Path file=root.resolve(key);
            if(!Files.isRegularFile(file)) {
                Path fallback=root.resolve("..").resolve("..").resolve(key).normalize();
                if(Files.isRegularFile(fallback)) file=fallback;
                else {problems.add("manifest "+manifestName+" lists a missing file: "+key);return;}
            }
            try {
                if(!sha256(Files.readString(file,StandardCharsets.UTF_8)).equals(entry.getValue().asText())) {
                    problems.add("manifest "+manifestName+" hash mismatch for "+key);
                }
            } catch(Exception failure) {
                problems.add("manifest "+manifestName+" cannot hash "+key);
            }
        });
        return problems;
    }

    private static String sha256(String text) throws Exception {
        MessageDigest digest=MessageDigest.getInstance("SHA-256");
        return HexFormat.of().formatHex(digest.digest(text.replace("\r\n","\n").getBytes(StandardCharsets.UTF_8)));
    }
}
