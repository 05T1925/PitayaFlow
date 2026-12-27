package dev.pitayaflow.backend;

import static org.junit.jupiter.api.Assertions.*;

import java.lang.reflect.Constructor;
import java.lang.reflect.Parameter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Random;
import java.util.TreeSet;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.beans.factory.config.YamlPropertiesFactoryBean;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.MutablePropertySources;
import org.springframework.core.env.PropertiesPropertySource;
import org.springframework.core.env.PropertySourcesPropertyResolver;
import org.springframework.core.io.ClassPathResource;

/**
 * PF-LV-13 Q20: the candidate window's top K and neighbour count are configuration, like the character
 * budget, and their defaults are the first segment's constants (5 and 3). No database: the configuration
 * is resolved the way Spring resolves it (application.yml placeholders over an environment source).
 */
class VideoQaWindowTest {

    /** The {@code @Value} expression on the Spring constructor parameter that reads {@code property}. */
    private static String valueExpression(String property) {
        Constructor<?> spring=Arrays.stream(VideoQaService.class.getDeclaredConstructors())
                .filter(constructor->constructor.isAnnotationPresent(Autowired.class)).findFirst().orElseThrow();
        for(Parameter parameter:spring.getParameters()) {
            Value value=parameter.getAnnotation(Value.class);
            if(value!=null&&value.value().startsWith("${"+property+":"))return value.value();
        }
        return fail("VideoQaService has no @Value parameter for "+property);
    }

    private static Properties applicationYml() {
        var yaml=new YamlPropertiesFactoryBean();
        yaml.setResources(new ClassPathResource("application.yml"));
        return yaml.getObject();
    }

    /** Resolve {@code expression} with {@code environment} in front of application.yml, as Spring orders them. */
    private static String resolve(String expression,Map<String,Object> environment) {
        var sources=new MutablePropertySources();
        sources.addFirst(new MapPropertySource("environment",environment));
        sources.addLast(new PropertiesPropertySource("application.yml",applicationYml()));
        return new PropertySourcesPropertyResolver(sources).resolveRequiredPlaceholders(expression);
    }

    @Test void q20TopHitsAndNeighboursComeFromTheEnvironmentWithTheFirstSegmentDefaults() {
        String topHits=valueExpression("pf.video-qa.top-hits"),neighbours=valueExpression("pf.video-qa.neighbours");
        assertEquals("${pf.video-qa.top-hits:5}",topHits);
        assertEquals("${pf.video-qa.neighbours:3}",neighbours);
        assertEquals("${PF_VIDEO_QA_TOP_HITS:5}",applicationYml().getProperty("pf.video-qa.top-hits"));
        assertEquals("${PF_VIDEO_QA_NEIGHBOURS:3}",applicationYml().getProperty("pf.video-qa.neighbours"));

        assertEquals("5",resolve(topHits,Map.of()));
        assertEquals("3",resolve(neighbours,Map.of()));
        assertEquals("2",resolve(topHits,Map.of("PF_VIDEO_QA_TOP_HITS","2")));
        assertEquals("1",resolve(neighbours,Map.of("PF_VIDEO_QA_NEIGHBOURS","1")));
    }

    // ---------------------------------------------------------------- the window itself

    private static List<Map<String,Object>> narration(int count) {
        var units=new ArrayList<Map<String,Object>>();
        for(int index=1;index<=count;index++) {
            Map<String,Object> unit=new LinkedHashMap<>();
            unit.put("id",VideoQaDraft.unitId(index));unit.put("start_ms",index*1000L);unit.put("text","t"+index);
            units.add(unit);
        }
        return units;
    }
    private static List<String> ids(List<Map<String,Object>> units) {
        return units.stream().map(unit->(String)unit.get("id")).toList();
    }
    private static List<String> range(int from,int to) {
        var out=new ArrayList<String>();
        for(int index=from;index<=to;index++)out.add(VideoQaDraft.unitId(index));
        return out;
    }

    @Test void q20SmallerTopHitsAndNeighboursServeASmallerWindow() {
        var narration=narration(40);
        // u99 is not narration (an INTERACTION id, say) and u5 repeats: both are skipped, as before.
        List<Long> ranked=List.of(5L,99L,20L,5L,35L,10L,30L,25L);

        var defaults=VideoQaService.window(narration,ranked,VideoQaService.DEFAULT_TOP_HITS,VideoQaService.DEFAULT_NEIGHBOURS);
        assertEquals(List.of("u5","u20","u35","u10","u30"),defaults.hits());
        var expected=new ArrayList<String>();
        expected.addAll(range(2,13));expected.addAll(range(17,23));expected.addAll(range(27,38));
        assertEquals(expected,ids(defaults.units()));

        var smaller=VideoQaService.window(narration,ranked,2,1);
        assertEquals(List.of("u5","u20"),smaller.hits());
        assertEquals(List.of("u4","u5","u6","u19","u20","u21"),ids(smaller.units()));

        var hitsOnly=VideoQaService.window(narration,ranked,1,0);
        assertEquals(List.of("u5"),hitsOnly.hits());
        assertEquals(List.of("u5"),ids(hitsOnly.units()));
    }

    @Test void q20DefaultsAreTheFirstSegmentConstants() {
        assertEquals(5,VideoQaService.DEFAULT_TOP_HITS);
        assertEquals(3,VideoQaService.DEFAULT_NEIGHBOURS);
    }

    @Test void q20OutOfRangeWindowSettingsAreRefusedAtStartup() {
        assertThrows(IllegalArgumentException.class,()->VideoQaService.requireWindow(0,3));
        assertThrows(IllegalArgumentException.class,()->VideoQaService.requireWindow(21,3));
        assertThrows(IllegalArgumentException.class,()->VideoQaService.requireWindow(5,-1));
        assertThrows(IllegalArgumentException.class,()->VideoQaService.requireWindow(5,11));
        assertDoesNotThrow(()->VideoQaService.requireWindow(1,0));
        assertDoesNotThrow(()->VideoQaService.requireWindow(20,10));
    }

    /**
     * The window as the first segment computed it ({@code 3357aa9}, {@code VideoQaService.window} with the
     * constants 5 and 3), copied verbatim apart from the signature. With the defaults the configurable
     * window must equal it on every input; the A2 rerun on a real database confirms the same end to end.
     */
    private static List<String> firstSegmentWindow(List<Map<String,Object>> narration,List<Long> ranked) {
        Map<String,Integer> position=new LinkedHashMap<>();
        for(int index=0;index<narration.size();index++)position.put((String)narration.get(index).get("id"),index);
        var hits=new ArrayList<String>();
        for(long id:ranked) {
            String unitId=VideoQaDraft.unitId(id);
            if(position.containsKey(unitId)&&!hits.contains(unitId))hits.add(unitId);
            if(hits.size()==5)break;
        }
        var chosen=new TreeSet<Integer>();
        for(String hit:hits) {
            int at=position.get(hit);
            for(int index=Math.max(0,at-3);index<=Math.min(narration.size()-1,at+3);index++)chosen.add(index);
        }
        var units=new ArrayList<String>();
        for(int index:chosen)units.add((String)narration.get(index).get("id"));
        units.add("|");units.addAll(hits);
        return units;
    }

    @Test void q20DefaultWindowEqualsTheFirstSegmentOnRandomInputs() {
        var random=new Random(20261121L);
        for(int round=0;round<2000;round++) {
            var narration=narration(1+random.nextInt(260));
            var ranked=new ArrayList<Long>();
            for(int pick=random.nextInt(12);pick>0;pick--)ranked.add(1L+random.nextInt(narration.size()+20));
            var window=VideoQaService.window(narration,ranked,VideoQaService.DEFAULT_TOP_HITS,VideoQaService.DEFAULT_NEIGHBOURS);
            var actual=new ArrayList<>(ids(window.units()));actual.add("|");actual.addAll(window.hits());
            assertEquals(firstSegmentWindow(narration,ranked),actual,"round "+round);
        }
    }
}
