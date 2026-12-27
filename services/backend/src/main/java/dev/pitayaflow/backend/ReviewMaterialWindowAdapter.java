package dev.pitayaflow.backend;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.pitayaflow.backend.interview.MaterialExcerptService;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.lang.Nullable;

/** Package-private adapter that keeps the evidence page below the DSH byte budget. */
final class ReviewMaterialWindowAdapter {
    private static final int SAFE_PAGE_BYTES = 200_000;
    private static final int MAX_EVIDENCE_PAGE_BYTES = MaterialExcerptService.DSH_TOOL_RESPONSE_LIMIT_BYTES;
    private static final int MATERIAL_METADATA_OVERHEAD_BYTES = 640;

    private final ObjectMapper mapper;
    private final MaterialExcerptService materialExcerpts;

    ReviewMaterialWindowAdapter(ObjectMapper mapper, MaterialExcerptService materialExcerpts) {
        this.mapper = mapper;
        this.materialExcerpts = materialExcerpts;
    }

    JsonNode boundEvidencePagePayload(Map<String, Object> content,
                                      List<Map<String, Object>> authorizedMaterials,
                                      List<Map<String, Object>> allSegments,
                                      List<Map<String, Object>> pageSegments,
                                      @Nullable JsonNode outlineNode) {
        return boundEvidencePagePayload(content, authorizedMaterials, allSegments, pageSegments, outlineNode, false);
    }

    JsonNode boundEvidencePagePayload(Map<String, Object> content,
                                      List<Map<String, Object>> authorizedMaterials,
                                      List<Map<String, Object>> allSegments,
                                      List<Map<String, Object>> pageSegments,
                                      @Nullable JsonNode outlineNode, boolean forceExcerpt) {
        int initialBytes = serializedUtf8Bytes(content);
        if ((initialBytes <= SAFE_PAGE_BYTES && !forceExcerpt) || authorizedMaterials.isEmpty()) return mapper.valueToTree(content);

        Map<String, Object> withoutMaterials = new LinkedHashMap<>(content);
        withoutMaterials.put("materials", List.of());
        int baseBytes = serializedUtf8Bytes(withoutMaterials);
        String questionContext = buildPageQuestionContext(allSegments, pageSegments, outlineNode);
        int targetCeiling = Math.min(SAFE_PAGE_BYTES, MAX_EVIDENCE_PAGE_BYTES - 16_384);
        int availableForMaterials = Math.max(0, targetCeiling - baseBytes
                - authorizedMaterials.size() * MATERIAL_METADATA_OVERHEAD_BYTES);
        content.put("materials", excerptMaterialsWithinBudget(authorizedMaterials, questionContext, availableForMaterials, forceExcerpt));

        int currentBytes = serializedUtf8Bytes(content);
        int guardPasses = 0;
        while (currentBytes >= MAX_EVIDENCE_PAGE_BYTES && availableForMaterials > 0 && guardPasses < 6) {
            guardPasses++;
            int overshoot = currentBytes - (MAX_EVIDENCE_PAGE_BYTES - 8_192);
            availableForMaterials = Math.max(0, availableForMaterials - Math.max(overshoot, availableForMaterials / 2));
            content.put("materials", excerptMaterialsWithinBudget(authorizedMaterials, questionContext, availableForMaterials, forceExcerpt));
            currentBytes = serializedUtf8Bytes(content);
        }
        if (currentBytes >= MAX_EVIDENCE_PAGE_BYTES) {
            content.put("materials", excerptMaterialsWithinBudget(authorizedMaterials, questionContext, 0, forceExcerpt));
        }
        return mapper.valueToTree(content);
    }

    private List<Map<String, Object>> excerptMaterialsWithinBudget(
            List<Map<String, Object>> authorizedMaterials, String questionContext, int totalBudget, boolean forceExcerpt) {
        int count = authorizedMaterials.size();
        int[] rawByteSizes = new int[count];
        long sumRawBytes = 0L;
        for (int i = 0; i < count; i++) {
            String text = authorizedMaterials.get(i).get("text") == null
                    ? "" : String.valueOf(authorizedMaterials.get(i).get("text"));
            rawByteSizes[i] = text.getBytes(StandardCharsets.UTF_8).length;
            sumRawBytes += rawByteSizes[i];
        }

        List<Map<String, Object>> result = new ArrayList<>(count);
        int remainingBudget = Math.max(0, totalBudget);
        long remainingRawWeight = sumRawBytes;
        for (int i = 0; i < count; i++) {
            Map<String, Object> original = authorizedMaterials.get(i);
            String rawText = original.get("text") == null ? "" : String.valueOf(original.get("text"));
            int rawBytes = rawByteSizes[i];
            long revision = original.get("revision") instanceof Number n ? n.longValue() : 1L;
            String sha256 = original.get("sha256") == null ? "" : String.valueOf(original.get("sha256"));
            int allocated = remainingBudget <= 0 || remainingRawWeight <= 0L ? 0
                    : (i == count - 1 ? remainingBudget
                    : (int) Math.floor((double) remainingBudget * rawBytes / remainingRawWeight));
            allocated = Math.max(0, Math.min(allocated, remainingBudget));
            remainingRawWeight = Math.max(0L, remainingRawWeight - rawBytes);

            Map<String, Object> view = new LinkedHashMap<>(original);
            view.put("material_version", revision);
            if ((!forceExcerpt || rawBytes <= 2_048) && rawBytes <= allocated
                    && rawBytes <= MaterialExcerptService.HARD_MAX_UTF8_BYTES) {
                remainingBudget = Math.max(0, remainingBudget - rawBytes);
                view.put("excerpted", false);
                view.put("truncated_material_bytes", 0);
                view.put("excerpt_count", rawText.isBlank() ? 0 : 1);
                result.add(view);
                continue;
            }
            int perMaterialBudget = Math.min(allocated, MaterialExcerptService.HARD_MAX_UTF8_BYTES);
            if (perMaterialBudget < MaterialExcerptService.MIN_MAX_UTF8_BYTES) {
                view.put("text", "");
                view.put("excerpted", true);
                view.put("truncated_material_bytes", rawBytes);
                view.put("excerpt_count", 0);
                result.add(view);
                continue;
            }
            MaterialExcerptService.ExcerptPageResult page = materialExcerpts.selectExcerptsForQuestion(
                    rawText, revision, sha256, questionContext, perMaterialBudget);
            StringBuilder joined = new StringBuilder();
            for (MaterialExcerptService.MaterialExcerpt excerpt : page.excerpts()) {
                if (!joined.isEmpty()) joined.append('\n').append('\n');
                joined.append(excerpt.excerptText());
            }
            String excerptText = joined.toString();
            remainingBudget = Math.max(0, remainingBudget
                    - excerptText.getBytes(StandardCharsets.UTF_8).length);
            view.put("text", excerptText);
            view.put("excerpted", true);
            view.put("truncated_material_bytes", page.truncatedMaterialBytes());
            view.put("excerpt_count", page.excerpts().size());
            result.add(view);
        }
        return result;
    }

    private int serializedUtf8Bytes(Map<String, Object> payload) {
        try {
            return mapper.writeValueAsBytes(payload).length;
        } catch (Exception error) {
            throw new IllegalStateException("failed to size review evidence page", error);
        }
    }

    private static String buildPageQuestionContext(List<Map<String, Object>> allSegments,
                                                   List<Map<String, Object>> pageSegments,
                                                   @Nullable JsonNode outlineNode) {
        Map<String, String> allTextById = new HashMap<>();
        for (Map<String, Object> segment : allSegments) {
            if (segment.get("id") != null && segment.get("text") != null) {
                allTextById.put(String.valueOf(segment.get("id")), String.valueOf(segment.get("text")));
            }
        }
        Set<String> pageIds = new HashSet<>();
        for (Map<String, Object> segment : pageSegments) {
            if (segment.get("id") != null) pageIds.add(String.valueOf(segment.get("id")));
        }
        StringBuilder context = new StringBuilder();
        if (outlineNode != null && outlineNode.path("groups").isArray()) {
            for (JsonNode group : outlineNode.path("groups")) {
                boolean covered = false;
                for (JsonNode id : group.path("question_ids")) {
                    if (pageIds.contains(id.asText())) covered = true;
                }
                if (!covered) {
                    for (JsonNode id : group.path("answer_ids")) {
                        if (pageIds.contains(id.asText())) covered = true;
                    }
                }
                if (!covered) continue;
                for (JsonNode id : group.path("question_ids")) {
                    String text = allTextById.get(id.asText());
                    if (text != null && !text.isBlank()) {
                        if (!context.isEmpty()) context.append('\n');
                        context.append(text);
                        if (context.length() >= 4000) return context.substring(0, 4000);
                    }
                }
            }
        }
        if (!context.isEmpty()) return context.toString();
        for (Map<String, Object> segment : pageSegments) {
            if ("INTERVIEWER".equals(segment.get("role")) && segment.get("text") != null) {
                if (!context.isEmpty()) context.append('\n');
                context.append(segment.get("text"));
                if (context.length() >= 4000) return context.substring(0, 4000);
            }
        }
        if (!context.isEmpty()) return context.toString();
        for (Map<String, Object> segment : pageSegments) {
            if (segment.get("text") != null) {
                if (!context.isEmpty()) context.append('\n');
                context.append(segment.get("text"));
                if (context.length() >= 4000) return context.substring(0, 4000);
            }
        }
        return context.toString();
    }
}
