package dev.pitayaflow.backend;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.pitayaflow.backend.assistant.CompanionAssistantService;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** S16 focused checks for the cancel-before-commit gate and policy contract symmetry. */
class S16CancelRaceAndPolicyCompatTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final Path CONTRACTS = Path.of("../../packages/contracts");

    private static PolicySnapshots policies() {
        return new PolicySnapshots(null, MAPPER, CONTRACTS.toString());
    }

    private static JsonNode vector() throws Exception {
        return MAPPER.readTree(Files.readString(CONTRACTS.resolve("policy-snapshot-vector.json"))).path("snapshot");
    }

    private static String resigned(ObjectNode snapshot) throws Exception {
        String hash = policies().contentHashOf(MAPPER.writeValueAsString(snapshot));
        snapshot.put("contentHash", hash);
        return MAPPER.writeValueAsString(snapshot);
    }

    @Test
    void cancelledOrTruncatedModelCannotCommit() {
        assertFalse(CompanionAssistantService.shouldCommit(true, true));
        assertFalse(CompanionAssistantService.shouldCommit(false, false));
        assertTrue(CompanionAssistantService.shouldCommit(false, true));
        assertFalse(CompanionAssistantService.shouldPrewarmTrace(true, true));
        assertFalse(CompanionAssistantService.shouldPrewarmTrace(false, false));
        assertTrue(CompanionAssistantService.shouldPrewarmTrace(false, true));
        assertTrue(CompanionAssistantService.isAbortResult(Map.of("status", "MODEL_STREAM_TRUNCATED", "persisted", false)));
        assertFalse(CompanionAssistantService.isAbortResult(Map.of("reply", "完整", "persisted", true)));
    }

    @Test
    void validSnapshotMatchesNodeContract() throws Exception {
        assertNull(policies().validateSnapshotJson(MAPPER.writeValueAsString(vector())));
    }

    @Test
    void boundedAndTypedFieldsFailClosed() throws Exception {
        ObjectNode tooManyCalls = (ObjectNode) vector().deepCopy();
        ((ObjectNode) tooManyCalls.path("foreground")).put("maxCalls", 0);
        assertEquals("foreground.maxCalls out of range", policies().validateSnapshotJson(resigned(tooManyCalls)));

        ObjectNode missingContext = (ObjectNode) vector().deepCopy();
        missingContext.remove("context");
        assertEquals("missing field: context", policies().validateSnapshotJson(resigned(missingContext)));
    }

    @Test
    void damagedHashAndUnknownSchemaAreRejected() throws Exception {
        ObjectNode damaged = (ObjectNode) vector().deepCopy();
        damaged.put("contentHash", "0".repeat(64));
        assertEquals("content hash mismatch", policies().validateSnapshotJson(MAPPER.writeValueAsString(damaged)));

        ObjectNode unknown = (ObjectNode) vector().deepCopy();
        unknown.put("schemaVersion", "99.0");
        assertEquals("invalid schemaVersion", policies().validateSnapshotJson(resigned(unknown)));
    }
}
