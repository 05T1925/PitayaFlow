package dev.pitayaflow.backend;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

/**
 * PF-LV-M1 B1 (C2): the Java half of {@code packages/contracts/error-codes.json}. The web client imports
 * the same file. Construction validates it and refuses to start on a malformed table, like
 * {@link ScenarioRegistry}.
 *
 * <p>Only the {@code http} section is read here; {@code job} must be an array (LV-18A fills it).
 * Fallback codes {@code HTTP_<status>} are produced by {@link #resolve} and never stored in the file.
 */
@Component
final class ErrorCodes {
    static final String VERSION="error-codes-1";
    static final Pattern CODE=Pattern.compile("^[A-Z][A-Z0-9_]{1,39}$");
    private static final Pattern FALLBACK=Pattern.compile("^HTTP_[0-9]+$");
    private static final Pattern CJK=Pattern.compile("[\\u4e00-\\u9fff]");
    private static final Set<String> TOP_LEVEL=Set.of("version","http","job");
    private static final Set<String> ENTRY_FIELDS=Set.of("code","status","message_zh","legacy_reasons");

    /** One row of the http section. */
    record Entry(String code,int status,String messageZh,List<String> legacyReasons) {}
    /** The envelope fields for one refusal; {@code registered} is false for an {@code HTTP_<status>} fallback. */
    record Resolved(String code,String message,boolean registered) {}

    private final Map<String,Entry> byCode;
    private final Map<String,String> codeByLegacy;

    @Autowired ErrorCodes(ObjectMapper mapper,@Value("${pf.agent.contracts-dir:packages/contracts}") String directory) {
        this(mapper,Path.of(directory).resolve("error-codes.json"));
    }

    ErrorCodes(ObjectMapper mapper,Path file) {
        Map<String,Entry> entries;
        try {
            entries=load(mapper,file);
        } catch(IllegalStateException failure) {
            throw failure;
        } catch(Exception failure) {
            throw new IllegalStateException("ERROR_CODES_INVALID: cannot read "+file,failure);
        }
        this.byCode=Map.copyOf(entries);
        Map<String,String> legacy=new HashMap<>();
        for(Entry entry:entries.values()) {for(String reason:entry.legacyReasons())legacy.put(reason,entry.code());}
        this.codeByLegacy=Map.copyOf(legacy);
    }

    Map<String,Entry> entries() {return byCode;}

    /**
     * B2: a reason that is itself a registered code stays; a registered legacy sentence maps to its code;
     * anything else is {@code HTTP_<status>}. The message always comes from the table, never from the reason.
     */
    Resolved resolve(int status,String reason) {
        if(reason!=null) {
            Entry entry=byCode.get(reason);
            if(entry!=null)return new Resolved(entry.code(),entry.messageZh(),true);
            String code=codeByLegacy.get(reason);
            if(code!=null)return new Resolved(code,byCode.get(code).messageZh(),true);
        }
        return new Resolved("HTTP_"+status,fallbackMessage(status),false);
    }

    /** Chinese text of a registered code. */
    String message(String code) {
        Entry entry=byCode.get(code);
        if(entry==null)throw new IllegalArgumentException("unregistered error code "+code);
        return entry.messageZh();
    }

    /** The generic entry named after the status (NOT_FOUND, CONFLICT, …); otherwise BAD_REQUEST or INTERNAL_SERVER_ERROR. */
    String fallbackMessage(int status) {
        HttpStatus known=HttpStatus.resolve(status);
        if(known!=null&&byCode.containsKey(known.name()))return byCode.get(known.name()).messageZh();
        return byCode.get(status<500?"BAD_REQUEST":"INTERNAL_SERVER_ERROR").messageZh();
    }

    private static Map<String,Entry> load(ObjectMapper mapper,Path file) throws Exception {
        if(!Files.isRegularFile(file)) throw new IllegalStateException("ERROR_CODES_INVALID: "+file+" does not exist");
        JsonNode root=mapper.readTree(Files.readString(file,StandardCharsets.UTF_8));
        List<String> problems=new ArrayList<>();
        if(root==null||!root.isObject()) throw new IllegalStateException("ERROR_CODES_INVALID: top level must be an object");
        root.fieldNames().forEachRemaining(name->{if(!TOP_LEVEL.contains(name))problems.add("unknown top-level field "+name);});
        if(!VERSION.equals(root.path("version").asText(null))) problems.add("version must be "+VERSION);
        if(!root.path("job").isArray()) problems.add("job must be an array");
        JsonNode http=root.path("http");
        Map<String,Entry> entries=new LinkedHashMap<>();
        Map<String,String> legacyOwners=new HashMap<>();
        if(!http.isArray()||http.isEmpty()) problems.add("http must be a non-empty array");
        else {
            for(int index=0;index<http.size();index++) {
                JsonNode node=http.get(index);
                String code=node.path("code").asText("");
                String label=code.isBlank()?"http["+index+"]":code;
                if(!node.isObject()){problems.add(label+" must be an object");continue;}
                node.fieldNames().forEachRemaining(name->{if(!ENTRY_FIELDS.contains(name))problems.add(label+" has unknown field "+name);});
                if(!node.path("code").isTextual()||!CODE.matcher(code).matches()) {problems.add(label+" code must match "+CODE.pattern());}
                else if(FALLBACK.matcher(code).matches()) {problems.add(label+" is a fallback code and must not be registered");}
                else if(entries.containsKey(code)) {problems.add("duplicate code "+code);}
                JsonNode statusNode=node.path("status");
                int status=statusNode.isInt()?statusNode.asInt():-1;
                if(status<400||status>599) problems.add(label+" status must be an integer 400-599");
                String message=node.path("message_zh").isTextual()?node.path("message_zh").asText():"";
                if(message.isBlank()||!CJK.matcher(message).find()) problems.add(label+" message_zh must be non-empty Chinese");
                List<String> legacy=new ArrayList<>();
                if(node.has("legacy_reasons")) {
                    JsonNode reasons=node.path("legacy_reasons");
                    if(!reasons.isArray()) problems.add(label+" legacy_reasons must be an array");
                    else for(JsonNode reason:reasons) {
                        String value=reason.isTextual()?reason.asText():"";
                        if(value.isBlank()){problems.add(label+" has a blank legacy reason");continue;}
                        String owner=legacyOwners.putIfAbsent(value,label);
                        if(owner!=null) problems.add("legacy reason \""+value+"\" appears under both "+owner+" and "+label);
                        if(message.contains(value)) problems.add(label+" message_zh repeats its legacy reason");
                        legacy.add(value);
                    }
                }
                if(!code.isBlank()&&message.contains(code)) problems.add(label+" message_zh repeats its code");
                if(!entries.containsKey(code)) entries.put(code,new Entry(code,status,message,List.copyOf(legacy)));
            }
            for(String reason:legacyOwners.keySet()) {
                if(entries.containsKey(reason)) problems.add("legacy reason \""+reason+"\" is also a code");
            }
            for(String anchor:List.of("BAD_REQUEST","INTERNAL_SERVER_ERROR")) {
                if(!entries.containsKey(anchor)) problems.add("fallback anchor "+anchor+" is missing");
            }
        }
        if(!problems.isEmpty()) throw new IllegalStateException("ERROR_CODES_INVALID: "+String.join("; ",problems));
        return entries;
    }
}
