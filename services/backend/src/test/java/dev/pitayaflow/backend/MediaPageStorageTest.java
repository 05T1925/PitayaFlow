package dev.pitayaflow.backend;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Files;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * PF-LV-M1 D1 (M12) on a real MySQL: 150 private media rows (some sharing one created_at) list as 100 + 50 through
 * the real controller and service; the body stays a JSON array, so a client that ignores the headers still works.
 * Only rows of this run's synthetic user are touched.
 */
@EnabledIfEnvironmentVariable(named="PF_S1_R2_INTEGRATION",matches="1")
class MediaPageStorageTest {
    static JdbcTemplate db;
    static long owner;
    static final String prefix="m1page_"+UUID.randomUUID().toString().replace("-","").substring(0,10);
    static final List<String> ids=new ArrayList<>();
    /** The order the list must return: created_at DESC, then id DESC for rows sharing a millisecond. */
    static final List<String> expectedOrder=new ArrayList<>();
    static MockMvc mvc;
    /** Rows the service's list query mapped; a page must read at most LIST_PAGE + 1 (the look-ahead row). */
    static final java.util.concurrent.atomic.AtomicInteger mapped=new java.util.concurrent.atomic.AtomicInteger();

    @BeforeAll static void setup() throws Exception {
        var source=new DriverManagerDataSource(System.getenv().getOrDefault("PF_DB_URL","jdbc:mysql://127.0.0.1:33761/pitayaflow?useSSL=false&allowPublicKeyRetrieval=true&connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true"),"pf_s1",System.getenv("PF_DB_PASSWORD"));
        Flyway.configure().dataSource(source).load().migrate();
        db=new JdbcTemplate(source);
        db.update("INSERT INTO pf_user(username,password_hash,role) VALUES(?,?,'USER')",prefix,"synthetic-test-only");
        owner=db.queryForObject("SELECT id FROM pf_user WHERE username=?",Long.class,prefix);
        Instant base=Instant.parse("2026-11-23T00:00:00.000Z");
        var rows=new ArrayList<java.util.Map.Entry<Instant,String>>();
        for(int index=0;index<150;index++) {
            String id=UUID.randomUUID().toString();ids.add(id);
            // three rows per millisecond: the (random) id breaks the tie, so the expected order is computed below
            Instant at=base.plusMillis(index/3);rows.add(java.util.Map.entry(at,id));
            db.update("INSERT INTO pf_media(id,owner_id,object_key,filename,content_sha256,size_bytes,kind,status,created_at) VALUES(?,?,?,?,?,3,'WAV','ACTIVE',?)",
                    id,owner,"media/"+id,"m1-page-"+index+".wav","0".repeat(64),Timestamp.from(at));
        }
        // ids are lower-case UUIDs with hyphens in fixed places, so String order equals the column's order
        rows.sort(java.util.Map.Entry.<Instant,String>comparingByKey().thenComparing(java.util.Map.Entry.comparingByValue()));
        for(int index=rows.size()-1;index>=0;index--)expectedOrder.add(rows.get(index).getValue());
        var tx=new TransactionTemplate(new DataSourceTransactionManager(source));
        JdbcTemplate counting=new JdbcTemplate(source) {
            @Override public <T> List<T> query(String sql,org.springframework.jdbc.core.RowMapper<T> mapper,Object... args) {
                return super.query(sql,(rs,row)->{mapped.incrementAndGet();return mapper.mapRow(rs,row);},args);
            }
        };
        var service=new MediaService(counting,null,null,tx,new ProbeTempFiles(Files.createTempDirectory("pf-m1-page-").toString()));
        mvc=MockMvcBuilders.standaloneSetup(new MediaController(service)).build();
    }
    @AfterAll static void cleanup() {
        if(db==null)return;
        for(String id:ids)db.update("DELETE FROM pf_media WHERE id=?",id);
        db.update("DELETE FROM pf_user WHERE id=?",owner);
    }

    @Test void m12OneHundredFiftyMediaListAsOneHundredThenFifty() throws Exception {
        var mapper=new ObjectMapper();
        mapped.set(0);
        MockHttpServletResponse first=mvc.perform(get("/api/v1/media").requestAttr("pf_user_id",owner)).andReturn().getResponse();
        assertEquals(MediaService.LIST_PAGE+1,mapped.get(),"the first page reads one look-ahead row, not the whole list");
        assertEquals(200,first.getStatus());
        JsonNode firstBody=mapper.readTree(first.getContentAsByteArray());
        assertTrue(firstBody.isArray(),"the body is still a plain array (old clients read only this)");
        assertEquals(100,firstBody.size());
        assertEquals("true",first.getHeader("X-Has-More"));
        String at=first.getHeader("X-Next-Before-Created-At"),id=first.getHeader("X-Next-Before-Id");
        assertNotNull(at);assertNotNull(id);
        assertEquals(id,firstBody.get(99).path("media_id").asText(),"the cursor is the last row returned");

        mapped.set(0);
        MockHttpServletResponse second=mvc.perform(get("/api/v1/media").param("beforeCreatedAt",at).param("beforeId",id)
                .requestAttr("pf_user_id",owner)).andReturn().getResponse();
        assertEquals(50,mapped.get(),"the second page reads only the rows after the cursor");
        JsonNode secondBody=mapper.readTree(second.getContentAsByteArray());
        assertEquals(50,secondBody.size());
        assertEquals("false",second.getHeader("X-Has-More"));
        assertNull(second.getHeader("X-Next-Before-Id"));

        var seen=new HashSet<String>();
        for(JsonNode item:firstBody)seen.add(item.path("media_id").asText());
        for(JsonNode item:secondBody)assertTrue(seen.add(item.path("media_id").asText()),"no row on both pages");
        assertEquals(new HashSet<>(ids),seen,"every row exactly once");
        var returned=new ArrayList<String>();
        for(JsonNode item:firstBody)returned.add(item.path("media_id").asText());
        for(JsonNode item:secondBody)returned.add(item.path("media_id").asText());
        assertEquals(expectedOrder,returned,"newest first; rows sharing a millisecond by id, descending, across the page boundary");
        assertTrue(firstBody.get(0).path("filename").asText().matches("m1-page-14[789]\\.wav"),"the newest millisecond comes first");
        assertTrue(secondBody.get(49).path("filename").asText().matches("m1-page-[012]\\.wav"),"the oldest millisecond comes last");
    }

    @Test void halfACursorIsRefused() throws Exception {
        var response=mvc.perform(get("/api/v1/media").param("beforeId",ids.getFirst()).requestAttr("pf_user_id",owner)).andReturn().getResponse();
        assertEquals(400,response.getStatus());
    }
}
