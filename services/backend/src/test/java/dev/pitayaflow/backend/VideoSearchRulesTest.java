package dev.pitayaflow.backend;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;
import static org.junit.jupiter.api.Assertions.*;

import com.tngtech.archunit.core.importer.ClassFileImporter;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * PF-LV-12 rules that need no database: normalisation and bigram cutting identical to the LV-01 LIKE2
 * arm (expected values below were produced by scripts/dev/lv-probes/retrieval-lib.mjs), LIKE escaping,
 * plan shape, snippet bounds, input validation, and the static half of R9 (no model/agent dependency).
 */
class VideoSearchRulesTest {
    @Test void bigramsMatchTheLv01Like2Arm() {
        Map<String,List<String>> expected=Map.of(
                "Rendezvous 哈希又叫什么名字？",List.of("re","en","nd","de","ez","zv","vo","ou","us","哈希","希又","又叫","叫什","什么","么名","名字"),
                "ＭｉｎＩＯ\u3000存放\u3000对象",List.of("mi","in","ni","io","存放","对象"),
                "100% 可用",List.of("10","00","可用"),
                "a_b",List.of(),
                "x²＋ﬁle",List.of("x2","fi","il","le"),
                "一致性哈希的环是什么样的？",List.of("一致","致性","性哈","哈希","希的","的环","环是","是什","什么","么样","样的"),
                "，。！",List.of(),
                "环",List.of());
        for(var entry:expected.entrySet())assertEquals(entry.getValue(),VideoSearchService.questionGrams(entry.getKey()),entry.getKey());
        assertEquals(List.of("rendezvous","哈希又叫什么名字"),VideoSearchService.runs("Rendezvous 哈希又叫什么名字？"));
    }

    @Test void gramsAreDistinctAndCapped() {
        assertEquals(List.of("哈希"),VideoSearchService.questionGrams("哈希 哈希 哈希"));
        StringBuilder wide=new StringBuilder();
        for(int code=0x4E00;code<0x4E00+90;code++)wide.appendCodePoint(code);
        assertEquals(VideoSearchService.MAX_TERMS,VideoSearchService.questionGrams(wide.toString()).size());
    }

    @Test void likePatternsEscapeEveryMetacharacter() {
        assertEquals("%100\\%%",VideoSearchService.likePattern("100%"));
        assertEquals("%a\\_b%",VideoSearchService.likePattern("a_b"));
        assertEquals("%c:\\\\temp%",VideoSearchService.likePattern("c:\\temp"));
        assertEquals("%\\%\\_\\\\%",VideoSearchService.likePattern("%_\\"));
        assertEquals("%it's \"q\" f(x)%",VideoSearchService.likePattern("it's \"q\" f(x)"));
    }

    @Test void keywordTermsAndLiteralTokens() {
        assertEquals(List.of("minio","100%","a_b"),VideoSearchService.keywordTerms("  MinIO\u3000100%  a_b MINIO "));
        assertEquals(List.of("100%","a_b","c:\\x"),VideoSearchService.literalTokens("什么是 100% 可用 a_b C:\\x 普通"));
        assertEquals(0,VideoSearchService.meaningfulLength("？！%_\\"));
        assertEquals(1,VideoSearchService.meaningfulLength("环"));
        assertEquals(2,VideoSearchService.meaningfulLength("a_b"));
    }

    @Test void planShapeIsFixedAndNeverInlinesTheQuery() {
        for(var mode:VideoSearchService.Mode.values()){
            for(String q:List.of("环","？","(","%","a")) assertNull(VideoSearchService.plan("v",1,q,mode),mode+" "+q);
            var plan=VideoSearchService.plan("v",1,"一致性 100% O'Brien",mode);
            assertNotNull(plan);
            assertTrue(plan.sql().contains("FORCE INDEX (idx_video_segment_source)"),plan.sql());
            assertTrue(plan.sql().contains("source_type<>'INTERACTION'"));
            assertTrue(plan.sql().contains("video_id=? AND source_version=?"));
            assertTrue(plan.sql().contains("ESCAPE"));
            assertTrue(plan.sql().endsWith("LIMIT 20"));
            assertFalse(plan.sql().contains("一致") || plan.sql().contains("100") || plan.sql().contains("Brien"),"user text only travels as parameters");
            assertFalse(plan.sql().contains("pf_video_danmu"));
            assertTrue(plan.args().contains("v") && plan.args().contains(1L));
        }
    }

    @Test void snippetStaysWithin120CharactersAroundTheHit() {
        assertEquals("短句。",VideoSearchService.snippet("短句。",List.of("短句")));
        String text="甲".repeat(300)+"目标词"+"乙".repeat(297);
        String snippet=VideoSearchService.snippet(text,List.of("目标"));
        assertTrue(snippet.codePointCount(0,snippet.length())<=VideoSearchService.SNIPPET_CHARS,snippet);
        assertTrue(snippet.contains("目标词"));
        assertTrue(snippet.startsWith("…") && snippet.endsWith("…"));
        String head=VideoSearchService.snippet("目标"+"丙".repeat(400),List.of("目标"));
        assertTrue(head.startsWith("目标") && head.endsWith("…"));
        assertTrue(VideoSearchService.snippet("𠀀".repeat(200),List.of("zz")).codePointCount(0,VideoSearchService.snippet("𠀀".repeat(200),List.of("zz")).length())<=120);
    }

    @Test void inputOutsideTheContractIsA400BeforeAnyRead() {
        var service=new VideoSearchService(null,null);
        var viewer=VideoSearchService.Viewer.learner(1);
        for(String q:new String[]{null,"","x".repeat(101),"𠀀".repeat(101)}){
            assertEquals(400,assertThrows(ApiError.class,()->service.search("v",1,q,"QUESTION",viewer)).getStatusCode().value());
        }
        assertEquals(400,assertThrows(ApiError.class,()->service.search("v",1,"哈希","FUZZY",viewer)).getStatusCode().value());
        assertDoesNotThrow(()->VideoSearchService.Mode.parse(null));
        assertEquals(VideoSearchService.Mode.QUESTION,VideoSearchService.Mode.parse(""));
        assertEquals(VideoSearchService.Mode.KEYWORD,VideoSearchService.Mode.parse("KEYWORD"));
    }

    @Test void searchDependsOnNoModelOrAgentClass() {
        var classes=new ClassFileImporter().importPackages("dev.pitayaflow.backend");
        noClasses().that().haveSimpleNameStartingWith("VideoSearch").and().haveSimpleNameNotEndingWith("Test")
                .should().dependOnClassesThat().haveSimpleNameStartingWith("Agent")
                .orShould().dependOnClassesThat().haveSimpleNameStartingWith("QuestionReview")
                .orShould().dependOnClassesThat().haveSimpleNameStartingWith("Deepgram")
                .orShould().dependOnClassesThat().haveSimpleNameStartingWith("PublicVideoNarration")
                .orShould().dependOnClassesThat().haveSimpleNameStartingWith("Job")
                .orShould().dependOnClassesThat().haveSimpleNameStartingWith("Transcript")
                .orShould().dependOnClassesThat().haveFullyQualifiedName("java.net.http.HttpClient")
                .orShould().dependOnClassesThat().haveFullyQualifiedName(ProcessBuilder.class.getName())
                .because("PF-LV-12 R9: in-video search never calls a model, an agent or an outside service")
                .check(classes);
    }
}
