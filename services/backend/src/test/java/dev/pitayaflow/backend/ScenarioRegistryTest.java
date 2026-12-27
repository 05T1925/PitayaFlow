package dev.pitayaflow.backend;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * PF-LV-12S S1/S5/S7 (Java side): the registry is validated when the API starts, refusals name the
 * scenario and the rule, an unknown mode is a classified error with no fallback, and the review
 * protocol triple is still the pinned one.
 */
class ScenarioRegistryTest {
    private static final ObjectMapper MAPPER=new ObjectMapper();
    private static final Path CONTRACTS=Path.of("../../packages/contracts");

    private static ScenarioRegistry real(){return new ScenarioRegistry(MAPPER,CONTRACTS);}

    @Test void twoScenariosWithOneToolAndDisjointModes() {
        var registry=real();
        assertEquals(3,registry.all().size());
        for(var scenario:registry.all()) assertFalse(scenario.tool().isBlank(),scenario.id());
        var modes=registry.all().stream().flatMap(item->item.modes().stream()).toList();
        assertEquals(modes.size(),Set.copyOf(modes).size(),"two scenarios must not share a mode");
        assertEquals("read_review_transcript",registry.scenarioForMode("review").tool());
        assertEquals("read_synthetic_transcript",registry.scenarioForMode("synthetic").tool());
        assertEquals("REVIEW",registry.scenarioForMode("review").policyOperation());
        assertEquals("AGENT",registry.scenarioForMode("synthetic").policyOperation());
        assertTrue(registry.protocolBound("review-live"));
        assertFalse(registry.protocolBound("live"));
    }

    @Test void unknownModeIsClassifiedAndNeverFallsBack() {
        for(String mode:new String[]{"unknown","","Review","review-live2"}) {
            var failure=assertThrows(IllegalStateException.class,()->real().scenarioForMode(mode));
            assertTrue(failure.getMessage().startsWith("UNKNOWN_SCENARIO_MODE"),failure.getMessage());
        }
    }

    @Test void reviewTripleIsUnchanged() {
        assertEquals("question-review-17",QuestionReviewService.RULE);
        assertEquals("pf-scripted-s2-14",QuestionReviewService.MODEL);
        assertEquals("read-review-transcript-3",QuestionReviewService.TOOL);
    }

    @Test void scenarioWithTwoToolsIsRefused(@TempDir Path temp) throws Exception {
        var registry=registryNode();
        ((ObjectNode)((ObjectNode)registry.path("scenarios").get(0))).putArray("tool").add("read_a").add("read_b");
        var failure=assertThrows(IllegalStateException.class,()->load(registry,temp));
        assertTrue(failure.getMessage().contains("SCENARIO_REGISTRY_INVALID"),failure.getMessage());
        assertTrue(failure.getMessage().contains("synthetic-general"),failure.getMessage());
    }

    @Test void twoScenariosClaimingOneModeIsRefused(@TempDir Path temp) throws Exception {
        var registry=registryNode();
        ((ObjectNode)((ObjectNode)registry.path("scenarios").get(1)))
                .putArray("modes").add("synthetic").add("review");
        var failure=assertThrows(IllegalStateException.class,()->load(registry,temp));
        assertTrue(failure.getMessage().contains("mode"),failure.getMessage());
        assertTrue(failure.getMessage().contains("synthetic"),failure.getMessage());
    }

    @Test void missingPromptIsRefused(@TempDir Path temp) throws Exception {
        var registry=registryNode();
        ((ObjectNode)((ObjectNode)registry.path("scenarios").get(1))).put("prompt","prompts/absent.txt");
        var failure=assertThrows(IllegalStateException.class,()->load(registry,temp));
        assertTrue(failure.getMessage().contains("prompt"),failure.getMessage());
    }

    @Test void manifestHashMismatchIsRefused(@TempDir Path temp) throws Exception {
        Files.writeString(temp.resolve("prompt.txt"),"placeholder\n");
        var manifest=MAPPER.createObjectNode();
        manifest.put("version","x");manifest.put("rule_version","x");
        var surface=manifest.putObject("surface");
        surface.put("prompt.txt","0".repeat(64));
        Files.writeString(temp.resolve("evil-manifest.json"),MAPPER.writeValueAsString(manifest));
        var registry=registryNode();
        for(var node:registry.path("scenarios")) ((ObjectNode)node).put("prompt","prompt.txt");
        ((ObjectNode)((ObjectNode)registry.path("scenarios").get(1))).put("protocol_manifest","evil-manifest.json");
        var file=temp.resolve("scenarios.json");
        Files.writeString(file,MAPPER.writeValueAsString(registry));
        var failure=assertThrows(IllegalStateException.class,()->new ScenarioRegistry(MAPPER,temp,file));
        assertTrue(failure.getMessage().contains("SCENARIO_REGISTRY_INVALID"),failure.getMessage());
    }

    @Test void unmappedPolicyOperationIsRefused(@TempDir Path temp) throws Exception {
        var registry=registryNode();
        ((ObjectNode)((ObjectNode)registry.path("scenarios").get(1))).put("policy_operation","ECHO");
        var loaded=load(registry,temp);
        var failure=assertThrows(IllegalStateException.class,
                ()->loaded.validateOperations(Set.of("PROBE","AGENT","REVIEW","VIDEO_ASR")));
        assertTrue(failure.getMessage().contains("ECHO"),failure.getMessage());
        assertDoesNotThrow(()->real().validateOperations(Set.of("PROBE","AGENT","REVIEW","VIDEO_ASR","VIDEO_QA")));
    }

    @Test void agentFailureCodeNamesTheScenarioError() {
        assertEquals("UNKNOWN_SCENARIO_MODE",AgentService.failureCode(
                "DSH bridge exited 1 diagnostic=PF_BRIDGE_FAILURE=Error classification=UNKNOWN_SCENARIO_MODE tree_confirmed=false"));
        assertEquals("AGENT_FAILED",AgentService.failureCode("DSH bridge exited 1 classification=runtime_error"));
    }

    private static ObjectNode registryNode() throws Exception {
        return (ObjectNode)MAPPER.readTree(Files.readString(CONTRACTS.resolve("scenarios.json")));
    }

    /** Writes only the registry into the temp dir; prompt and manifest still resolve against the real contracts. */
    private static ScenarioRegistry load(ObjectNode registry,Path temp) throws Exception {
        var file=temp.resolve("scenarios.json");
        Files.writeString(file,MAPPER.writeValueAsString(registry));
        return new ScenarioRegistry(MAPPER,CONTRACTS,file);
    }

    @Test void arrayTypedModesAreRefused(@TempDir Path temp) throws Exception {
        var registry=registryNode();
        ((ObjectNode)((ObjectNode)registry.path("scenarios").get(0))).set("modes",MAPPER.createArrayNode());
        var failure=assertThrows(IllegalStateException.class,()->load(registry,temp));
        assertTrue(failure.getMessage().contains("mode"),failure.getMessage());
    }
}
