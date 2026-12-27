package dev.pitayaflow.backend;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import org.junit.jupiter.api.Test;

/** Cross-language hash vector and re-signing semantics; no database required. */
class PolicySnapshotTest {
    private static final ObjectMapper MAPPER=new ObjectMapper();
    private static final Path CONTRACTS=Path.of("../../packages/contracts");

    private static PolicySnapshots snapshots() {
        return new PolicySnapshots(null,MAPPER,CONTRACTS.toString());
    }

    private static JsonNode vector() throws Exception {
        return MAPPER.readTree(Files.readString(CONTRACTS.resolve("policy-snapshot-vector.json"))).path("snapshot");
    }

    @Test void javaReproducesTheNodeContentHash() throws Exception {
        JsonNode snapshot=vector();
        String json=MAPPER.writeValueAsString(snapshot);
        assertEquals(snapshot.path("contentHash").asText(),snapshots().contentHashOf(json),
                "Java canonical JSON must match the Node contract hash for the shared vector");
    }

    @Test void tamperedMaxCallsChangesTheHash() throws Exception {
        JsonNode snapshot=vector();
        ((ObjectNode)snapshot.path("foreground")).put("maxCalls",9);
        assertNotEquals(snapshot.path("contentHash").asText(),snapshots().contentHashOf(MAPPER.writeValueAsString(snapshot)));
    }

    @Test void finalizedSnapshotReSignsAndRejectsTheOldHash() throws Exception {
        JsonNode snapshot=vector();
        String original=MAPPER.writeValueAsString(snapshot);
        Instant accepted=Instant.parse(snapshot.path("acceptedAt").asText());
        String finalized=snapshots().finalizeSnapshot(original,accepted.plusSeconds(3600),"FEEDBACK");
        JsonNode resigned=MAPPER.readTree(finalized);
        assertEquals("FEEDBACK",resigned.path("windowReason").asText());
        assertEquals(resigned.path("contentHash").asText(),snapshots().contentHashOf(finalized));
        assertNotEquals(snapshot.path("contentHash").asText(),resigned.path("contentHash").asText());
        ((ObjectNode)resigned).put("contentHash",snapshot.path("contentHash").asText());
        assertNotEquals(resigned.path("contentHash").asText(),snapshots().contentHashOf(MAPPER.writeValueAsString(resigned)),
                "the old hash must not verify the extended snapshot");
    }

    @Test void standardFinalizeStaysInsideTheInitialWindow() throws Exception {
        JsonNode snapshot=vector();
        Instant accepted=Instant.parse(snapshot.path("acceptedAt").asText());
        assertThrows(IllegalArgumentException.class,()->snapshots().finalizeSnapshot(MAPPER.writeValueAsString(snapshot),accepted.plusSeconds(1201),"STANDARD"));
        String extended=snapshots().finalizeSnapshot(MAPPER.writeValueAsString(snapshot),accepted.plusSeconds(300),"STANDARD");
        assertEquals(Instant.parse(MAPPER.readTree(extended).path("effectiveDeadline").asText()),accepted.plusSeconds(300));
    }
}
