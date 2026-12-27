package dev.pitayaflow.backend;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Startup guard: undeclared or unowned tools must abort construction with the tool name. */
class ToolCatalogGuardTest {
    private static final ObjectMapper MAPPER=new ObjectMapper();
    private static final Path CONTRACTS=Path.of("../../packages/contracts");
    private static final String REQUIRED="read_synthetic_transcript,read_review_transcript";

    @Test void realCatalogPasses() {
        assertDoesNotThrow(()->new ToolCatalogGuard(MAPPER,CONTRACTS,REQUIRED));
    }

    @Test void extraRegisteredToolFailsStartup() {
        var failure=assertThrows(IllegalStateException.class,()->new ToolCatalogGuard(MAPPER,CONTRACTS,REQUIRED+",shell"));
        assertTrue(failure.getMessage().contains("shell"),failure.getMessage());
    }

    @Test void skillToolWithoutDeclarationFails(@TempDir Path temp) throws Exception {
        var snapshot=MAPPER.readTree(Files.readString(CONTRACTS.resolve("tool-catalog-snapshot.json")));
        snapshot.path("tools").forEach(tool->{
            if("read_review_transcript".equals(tool.path("name").asText())) ((com.fasterxml.jackson.databind.node.ObjectNode)tool).putArray("declaredBy");
        });
        Files.writeString(temp.resolve("tool-catalog-snapshot.json"),MAPPER.writeValueAsString(snapshot));
        var failure=assertThrows(IllegalStateException.class,()->new ToolCatalogGuard(MAPPER,temp,REQUIRED));
        assertTrue(failure.getMessage().contains("read_review_transcript"),failure.getMessage());
    }
}
