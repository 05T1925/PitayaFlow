package dev.pitayaflow.backend;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

/**
 * PF-LV-M1 B4 (M7): every reason an {@code ApiError} can carry is in {@code error-codes.json}, as a code or as a
 * legacy sentence. The test reads the main sources, so a new {@code ApiError.bad("…")} with an unregistered
 * sentence turns it red until the sentence is registered.
 *
 * <p>Reasons that are not a single literal are pinned below by file and expression. A new non-literal reason
 * is red too: decide its code (or accept the {@code HTTP_<status>} fallback) and add it here.
 */
class ErrorCodeContractTest {
    private static final Path MAIN=Path.of("src/main/java/dev/pitayaflow/backend");
    private static final Pattern CALL=Pattern.compile("ApiError\\.(bad|conflict|missing|unauthorized)\\(|new ApiError\\(");
    private static final Pattern LITERAL=Pattern.compile("\"((?:[^\"\\\\]|\\\\.)*)\"");
    private static final Pattern LEADING_CODE=Pattern.compile("^\"([A-Z][A-Z0-9_]{1,39}) ");

    /** file → expression → how it resolves. "LEADING" = its leading code is registered; "FALLBACK" = HTTP_<status>. */
    private static final Map<String,String> DYNAMIC=Map.ofEntries(
        Map.entry("ApiError.java|reason","FACTORY"),
        Map.entry("PublicVideoNarration.java|failure.code","ASR_CONFIG_CODES"),
        Map.entry("TranscriptService.java|failure.code","ASR_CONFIG_CODES"),
        Map.entry("QuestionReviewService.java|\"GRANT_EXPIRED 已过期 \"+seconds+\" 秒\"","LEADING"),
        Map.entry("VideoLearningService.java|\"limit must be between 1 and \"+WINDOW_MAX","FALLBACK"),
        Map.entry("VideoQaService.java|\"question must be 1 to \"+MAX_QUESTION_CHARS+\" characters\"","FALLBACK"),
        Map.entry("VideoQaService.java|\"QUERY_INVALID query must be 1 to \"+MAX_QUERY_CHARS+\" characters\"","LEADING"),
        Map.entry("VideoQaService.java|\"TOOL_CALL_LIMIT call \"+count.calls+\" over \"+count.toolCallLimit","LEADING"),
        Map.entry("VideoQaService.java|\"QUERY_BUDGET_EXCEEDED at most \"+maxQueries+\" query calls per attempt\"","LEADING"),
        Map.entry("VideoSearchService.java|\"search query must be 1 to \"+MAX_QUERY_CHARS+\" characters\"","FALLBACK"));

    record Site(String file,int line,String kind,String expression) {}

    @Test void m7EveryApiErrorReasonIsRegistered() throws Exception {
        var codes=new ErrorCodes(new ObjectMapper(),ErrorCodesTest.FILE);
        Map<String,String> legacy=new LinkedHashMap<>();
        codes.entries().values().forEach(entry->entry.legacyReasons().forEach(reason->legacy.put(reason,entry.code())));
        List<Site> sites=sites();
        List<String> problems=new ArrayList<>();
        Map<String,Integer> dynamicSeen=new TreeMap<>();
        int literal=0,noArgument=0;
        for(Site site:sites) {
            String where=site.file()+":"+site.line();
            if(site.expression().isEmpty()){noArgument++;continue;} // missing()/unauthorized(): the literal is in ApiError.java
            Matcher whole=LITERAL.matcher(site.expression());
            if(whole.matches()) {
                literal++;
                String reason=whole.group(1).replace("\\\"","\"").replace("\\\\","\\");
                if(!codes.entries().containsKey(reason)&&!legacy.containsKey(reason))problems.add(where+" unregistered reason \""+reason+"\"");
                continue;
            }
            String key=site.file()+"|"+site.expression();
            String rule=DYNAMIC.get(key);
            dynamicSeen.merge(key,1,Integer::sum);
            if(rule==null){problems.add(where+" non-literal reason not pinned in ErrorCodeContractTest.DYNAMIC: "+site.expression());continue;}
            if(rule.equals("LEADING")) {
                Matcher leading=LEADING_CODE.matcher(site.expression());
                if(!leading.find()||!codes.entries().containsKey(leading.group(1)))problems.add(where+" leading code is not registered: "+site.expression());
            }
        }
        for(String code:asrConfigCodes()) {if(!codes.entries().containsKey(code))problems.add("DeepgramAsr.uri() code "+code+" is not registered");}
        for(String key:DYNAMIC.keySet()) {if(!dynamicSeen.containsKey(key))problems.add("pinned expression no longer exists: "+key);}
        assertTrue(problems.isEmpty(),String.join("\n",problems));
        long outsideApiError=sites.stream().filter(site->!site.file().equals("ApiError.java")).count();
        System.out.println("PF-LV-M1 B4: call sites="+sites.size()+" (outside ApiError.java "+outsideApiError+"), literal="+literal
                +", no-argument="+noArgument+", pinned non-literal="+dynamicSeen.values().stream().mapToInt(Integer::intValue).sum()
                +", codes="+codes.entries().size()+", legacy sentences="+legacy.size());
        assertTrue(literal>=100,"the scanner found the literal reasons ("+literal+")");
    }

    /** The codes DeepgramAsr.validateConfig() can throw; both accept paths turn them into an ApiError reason. */
    static List<String> asrConfigCodes() throws Exception {
        String source=Files.readString(MAIN.resolve("DeepgramAsr.java"),StandardCharsets.UTF_8);
        int start=source.indexOf("URI uri()");
        assertTrue(start>0,"DeepgramAsr.uri() moved; update the scanner");
        int end=source.indexOf("void validateConfig()",start);
        assertTrue(end>start,"DeepgramAsr.validateConfig() must follow uri()");
        List<String> found=new ArrayList<>();
        Matcher matcher=Pattern.compile("new Failure\\(\"([A-Z0-9_]+)\"\\)").matcher(source.substring(start,end));
        while(matcher.find()) {if(!found.contains(matcher.group(1)))found.add(matcher.group(1));}
        assertFalse(found.isEmpty());
        return found;
    }

    static List<Site> sites() throws Exception {
        List<Site> out=new ArrayList<>();
        try(Stream<Path> files=Files.list(MAIN)) {
            for(Path file:files.filter(path->path.toString().endsWith(".java")).sorted().toList()) {
                String source=Files.readString(file,StandardCharsets.UTF_8);
                Matcher call=CALL.matcher(source);
                while(call.find()) {
                    int close=matching(source,call.end());
                    String arguments=source.substring(call.end(),close).trim();
                    String reason=call.group(1)==null?secondArgument(arguments):arguments;
                    int line=(int)source.substring(0,call.start()).chars().filter(ch->ch=='\n').count()+1;
                    out.add(new Site(file.getFileName().toString(),line,call.group(1)==null?"new":call.group(1),reason.replaceAll("\\s+"," ").trim()));
                }
            }
        }
        return out;
    }

    /** Index of the ')' closing the call whose '(' ends at {@code from}; string and char literals are skipped. */
    private static int matching(String source,int from) {
        int depth=1;
        for(int index=from;index<source.length();index++) {
            char ch=source.charAt(index);
            if(ch=='"'||ch=='\''){index=skipLiteral(source,index,ch);continue;}
            if(ch=='(') {depth++;}
            else if(ch==')'&&--depth==0) {return index;}
        }
        throw new IllegalStateException("unbalanced call at "+from);
    }

    private static int skipLiteral(String source,int start,char quote) {
        for(int index=start+1;index<source.length();index++) {
            char ch=source.charAt(index);
            if(ch=='\\'){index++;continue;}
            if(ch==quote)return index;
        }
        throw new IllegalStateException("unterminated literal at "+start);
    }

    /** {@code new ApiError(HttpStatus.X, reason)}: the text after the first top-level comma. */
    private static String secondArgument(String arguments) {
        int depth=0;
        for(int index=0;index<arguments.length();index++) {
            char ch=arguments.charAt(index);
            if(ch=='"'||ch=='\''){index=skipLiteral(arguments,index,ch);continue;}
            if(ch=='(') {depth++;}
            else if(ch==')') {depth--;}
            else if(ch==','&&depth==0) {return arguments.substring(index+1).trim();}
        }
        throw new IllegalStateException("new ApiError without a reason: "+arguments);
    }
}
