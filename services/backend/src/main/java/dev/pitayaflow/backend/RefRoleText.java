package dev.pitayaflow.backend;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * PF-MR2-07: how a report marks 待确认 segments, read from packages/contracts/pending-role-text.json.
 *
 * <p>The role on each reference is written once, when the server publishes the report
 * (QuestionReviewService.normalizeRefs). This class only reads that field and the question status;
 * it never looks the transcript up again. The page (apps/web/src/lib/ref-roles.js) reads the same
 * contract file, and both read packages/contracts/ref-role-render-cases.json in their tests.
 */
final class RefRoleText {
    static final String FILE="pending-role-text.json";
    private static volatile RefRoleText defaults;

    private final String pendingRole,marker,legacyNotice,adviceNotice;
    private final int markedFromSchema;

    private RefRoleText(String pendingRole,int markedFromSchema,String marker,String legacyNotice,String adviceNotice) {
        this.pendingRole=pendingRole;this.markedFromSchema=markedFromSchema;this.marker=marker;
        this.legacyNotice=legacyNotice;this.adviceNotice=adviceNotice;
    }

    /** Fails at construction, like the other contract readers: a missing or blank text must not fall back to a copy. */
    static RefRoleText load(ObjectMapper mapper,String directory) {
        JsonNode parsed;
        try {
            parsed=mapper.readTree(Files.readString(Path.of(directory,FILE),StandardCharsets.UTF_8));
        } catch(IOException error) {
            throw new IllegalStateException(FILE+" unavailable in "+directory,error);
        }
        JsonNode schema=parsed.path("role_marked_from_schema");
        if(!schema.isIntegralNumber()||schema.asInt()<1)throw new IllegalStateException(FILE+" role_marked_from_schema missing");
        return new RefRoleText(text(parsed,"pending_role"),schema.asInt(),text(parsed,"ref_marker"),
                text(parsed,"legacy_notice"),text(parsed,"advice_notice"));
    }

    /**
     * For callers without the Spring contract directory (tests and import tools calling
     * QuestionReviewService.exportBody directly): the configured directory when one is set, else the
     * repository's packages/contracts seen from the repository root or from services/backend.
     */
    static RefRoleText defaults() {
        RefRoleText value=defaults;
        if(value!=null)return value;
        synchronized(RefRoleText.class) {
            if(defaults==null) {
                List<String> candidates=new ArrayList<>();
                String configured=System.getProperty("pf.agent.contracts-dir",System.getenv("PF_CONTRACTS_DIR"));
                if(configured!=null&&!configured.isBlank())candidates.add(configured);
                candidates.add("packages/contracts");candidates.add("../../packages/contracts");
                String directory=candidates.stream().filter(path->Files.isRegularFile(Path.of(path,FILE))).findFirst()
                        .orElseThrow(()->new IllegalStateException(FILE+" not found in "+candidates));
                defaults=load(new ObjectMapper(),directory);
            }
            return defaults;
        }
    }

    private static String text(JsonNode parsed,String key) {
        JsonNode value=parsed.path(key);
        if(!value.isTextual()||value.asText().isBlank())throw new IllegalStateException(FILE+" "+key+" missing or blank");
        return value.asText();
    }

    /** True when the report wrote a role on every reference (report_schema at or above the contract's). */
    boolean rolesRecorded(JsonNode report) {return report.path("report_schema").asInt(0)>=markedFromSchema;}

    /** The marker next to one reference, or null. Older reports never mark a single reference. */
    String marker(JsonNode report,JsonNode ref) {
        return rolesRecorded(report)&&pendingRole.equals(ref.path("role").asText(null))?marker:null;
    }

    /** One line above the reference lists of a 待确认 question in a report that recorded no roles, or null. */
    String legacyNotice(JsonNode report,JsonNode question) {
        return !rolesRecorded(report)&&AnswerStatus.UNCERTAIN.equals(question.path("status").asText())?legacyNotice:null;
    }

    /** The line in front of the practice card and the revised answer, decided by the question status, or null. */
    String adviceNotice(JsonNode question) {
        return AnswerStatus.UNCERTAIN.equals(question.path("status").asText())?adviceNotice:null;
    }
}
