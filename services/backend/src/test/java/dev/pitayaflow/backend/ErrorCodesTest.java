package dev.pitayaflow.backend;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.Set;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * PF-LV-M1 M16 (Java half): {@code error-codes.json} is read once here and once by the web test
 * ({@code apps/web/src/lib/error-codes.test.js}); both check code format, code uniqueness, legacy reasons
 * unique across the file and {@code job} being an array. A malformed file refuses startup.
 */
class ErrorCodesTest {
    private static final ObjectMapper MAPPER=new ObjectMapper();
    static final Path FILE=Path.of("../../packages/contracts/error-codes.json");

    @Test void theRealTableIsValid() throws Exception {
        var codes=new ErrorCodes(MAPPER,FILE);
        assertTrue(codes.entries().size()>=100,"one table for the whole API");
        Set<String> legacy=new HashSet<>();
        for(var entry:codes.entries().values()) {
            assertTrue(ErrorCodes.CODE.matcher(entry.code()).matches(),entry.code());
            assertTrue(entry.status()>=400&&entry.status()<=599,entry.code());
            for(String reason:entry.legacyReasons())assertTrue(legacy.add(reason),"legacy reason twice: "+reason);
        }
        var root=MAPPER.readTree(Files.readString(FILE,StandardCharsets.UTF_8));
        assertEquals(ErrorCodes.VERSION,root.path("version").asText());
        assertTrue(root.path("job").isArray(),"job is an array");
        assertEquals(0,root.path("job").size(),"job stays empty until LV-18A");
        assertEquals(Set.of("version","http","job"),fieldNames(root));
        assertEquals(codes.entries().size(),root.path("http").size(),"no code is listed twice");
    }

    @Test void resolveUsesCodesThenLegacySentencesThenTheFallback() {
        var codes=new ErrorCodes(MAPPER,FILE);
        assertEquals("QA_BUSY",codes.resolve(429,"QA_BUSY").code());
        assertEquals("VIDEO_VERSION_CHANGED",codes.resolve(409,"video source version changed").code());
        var unknown=codes.resolve(409,"some new english reason");
        assertEquals("HTTP_409",unknown.code());assertFalse(unknown.registered());
        assertEquals(codes.message("CONFLICT"),unknown.message());
        assertEquals(codes.message("BAD_REQUEST"),codes.resolve(418,null).message(),"4xx without a generic entry");
        assertEquals(codes.message("INTERNAL_SERVER_ERROR"),codes.resolve(502,null).message(),"5xx without a generic entry");
    }

    @Test void m16DuplicateCodeIsRefused(@TempDir Path temp) throws Exception {
        refused(temp,root->((ArrayNode)root.path("http")).add(((ObjectNode)root.path("http").get(1)).deepCopy()),"duplicate code UNAUTHORIZED");
    }

    @Test void m16DuplicateLegacyReasonIsRefused(@TempDir Path temp) throws Exception {
        refused(temp,root->((ArrayNode)root.path("http").get(0).withArray("legacy_reasons")).add("resource not found"),"legacy reason \"resource not found\"");
    }

    @Test void m16BadCodeFormatIsRefused(@TempDir Path temp) throws Exception {
        refused(temp,root->((ObjectNode)root.path("http").get(0)).put("code","bad-code"),"code must match");
        refused(temp,root->((ObjectNode)root.path("http").get(0)).put("code","A"+"B".repeat(40)),"code must match");
        refused(temp,root->((ObjectNode)root.path("http").get(5)).put("code","HTTP_409"),"fallback code");
    }

    @Test void m16JobMustBeAnArray(@TempDir Path temp) throws Exception {
        refused(temp,root->root.put("job","none"),"job must be an array");
        refused(temp,root->root.remove("job"),"job must be an array");
    }

    @Test void m16OtherStructureRules(@TempDir Path temp) throws Exception {
        refused(temp,root->((ObjectNode)root.path("http").get(0)).put("status",399),"status must be an integer 400-599");
        refused(temp,root->((ObjectNode)root.path("http").get(0)).put("message_zh","bad request"),"message_zh must be non-empty Chinese");
        refused(temp,root->((ObjectNode)root.path("http").get(0)).put("hint","x"),"unknown field hint");
        refused(temp,root->root.put("fallback","x"),"unknown top-level field fallback");
        refused(temp,root->root.put("version","error-codes-2"),"version must be error-codes-1");
        refused(temp,root->((ObjectNode)root.path("http").get(1)).put("message_zh","请先登录 login required"),"repeats its legacy reason");
    }

    @Test void m16AMalformedTableRefusesStartup(@TempDir Path temp) throws Exception {
        Files.writeString(temp.resolve("error-codes.json"),"{\"version\":\"error-codes-1\",\"http\":[{\"code\":\"X\"}],\"job\":[]}");
        var failure=assertThrows(IllegalStateException.class,()->new ErrorCodes(MAPPER,temp.toString()));
        assertTrue(failure.getMessage().startsWith("ERROR_CODES_INVALID"),failure.getMessage());
        assertThrows(IllegalStateException.class,()->new ErrorCodes(MAPPER,temp.resolve("missing").toString()));
        // The Spring path: a component whose injection constructor reads pf.agent.contracts-dir.
        assertNotNull(ErrorCodes.class.getAnnotation(Component.class));
        var constructor=ErrorCodes.class.getDeclaredConstructor(ObjectMapper.class,String.class);
        assertTrue(constructor.isAnnotationPresent(Autowired.class));
        assertEquals("${pf.agent.contracts-dir:packages/contracts}",constructor.getParameters()[1].getAnnotation(Value.class).value());
    }

    private static void refused(Path temp,Consumer<ObjectNode> change,String expected) throws Exception {
        ObjectNode root=(ObjectNode)MAPPER.readTree(Files.readString(FILE,StandardCharsets.UTF_8));
        change.accept(root);
        Path file=temp.resolve("error-codes.json");
        Files.writeString(file,MAPPER.writeValueAsString(root),StandardCharsets.UTF_8);
        var failure=assertThrows(IllegalStateException.class,()->new ErrorCodes(MAPPER,file));
        assertTrue(failure.getMessage().startsWith("ERROR_CODES_INVALID"),failure.getMessage());
        assertTrue(failure.getMessage().contains(expected),failure.getMessage());
    }

    private static Set<String> fieldNames(com.fasterxml.jackson.databind.JsonNode node){Set<String> names=new HashSet<>();node.fieldNames().forEachRemaining(names::add);return names;}
}
