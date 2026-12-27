package dev.pitayaflow.backend;

import static org.junit.jupiter.api.Assertions.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

class ReviewLegacyDisclosureTest {
    @Test void aLiveModelDoesNotProveAudioOrAsr() {
        var old=new ObjectMapper().createObjectNode();
        old.put("report_schema",4);old.put("synthetic_model",false);
        old.put("disclosure","本报告由真实供应商模型生成；录音为真实录音，转写由 ASR 产出。");
        String original=old.toString();
        String shown=QuestionReviewService.disclosureLine(old);
        assertTrue(shown.contains("旧版披露纠正"),shown);
        assertTrue(shown.contains("不能证明"),shown);
        assertEquals(original,old.toString());
    }
}
