package dev.pitayaflow.backend;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;

/**
 * PF-JUDGE-01 D: the page must never show a bare reason code.
 *
 * <p>The contract lists every reason with its Chinese label; the frontend map is tested against
 * the same file. This test closes the loop from the other side: every reason the Java validator
 * can emit must appear in that contract, so adding a new reason without a label fails here.
 */
class ReviewDegradationReasonsTest {
    private static final ObjectMapper MAPPER=new ObjectMapper();

    @Test void everyEmittedReasonIsInTheSharedContract() throws Exception {
        JsonNode contract=MAPPER.readTree(Files.readString(Path.of("../../packages/contracts/review-degradation-reasons.json"))).path("reasons");
        Set<String> declared=new TreeSet<>();
        contract.fieldNames().forEachRemaining(declared::add);
        assertFalse(declared.isEmpty(),"contract must list reasons");
        for(JsonNode text:contract)assertFalse(text.asText().isBlank(),"every reason needs a label");
        // PF-MR2-06: a retired code keeps its label for old reports but must no longer be emitted, so it
        // is compared as "not declared for new reports" (it is also asserted absent from the emitters).
        Set<String> retired=new TreeSet<>();
        MAPPER.readTree(Files.readString(Path.of("../../packages/contracts/review-degradation-reasons.json"))).path("retired")
                .fieldNames().forEachRemaining(retired::add);
        for(String code:retired)assertTrue(declared.contains(code),code+" is retired but has no label for old reports");
        declared.removeAll(retired);

        String source=Files.readString(Path.of("src/main/java/dev/pitayaflow/backend/QuestionReviewService.java"));
        Set<String> emitted=new TreeSet<>();
        Matcher dropped=Pattern.compile("downgrades\\.add\\(\"([A-Za-z_]+)\"\\)").matcher(source);
        while(dropped.find())emitted.add(dropped.group(1));
        Matcher rejected=Pattern.compile("reason=\"([a-z_]+)\"").matcher(source);
        while(rejected.find())emitted.add(rejected.group(1));
        String practice=Files.readString(Path.of("src/main/java/dev/pitayaflow/backend/PracticeCardRules.java"));
        Matcher practiceReasons=Pattern.compile("\"(PRACTICE_[A-Z_]+|NO_ANSWER_NO_PRACTICE|INTERNAL_REFERENCE_IN_TEXT|FIELD_LABEL_IN_TEXT)\"").matcher(practice);
        while(practiceReasons.find())emitted.add(practiceReasons.group(1));
        assertFalse(emitted.isEmpty(),"the validator must emit reasons");
        assertEquals(declared,emitted,"a validator reason is missing from the shared contract (or vice versa)");
    }
}
