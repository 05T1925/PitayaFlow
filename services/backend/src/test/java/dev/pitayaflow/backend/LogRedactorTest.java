package dev.pitayaflow.backend;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * PF-LV-M1 D2 (M13): credentials in an exception message never reach the log. The review failure line is
 * captured from the real {@code QuestionReviewService.run} catch block, with an exception carrying a Bearer
 * token, an sk- key, a JSON apiKey, a password assignment and Basic credentials.
 */
class LogRedactorTest {
    private static final String[] SECRETS={"eyJhbGciOiJIUzI1NiJ9.payload.sig","sk-live-0123456789abcdef","k-json-secret-42",
            "hunter2-password","dXNlcjpwYXNzd29yZA==","tok-777-xyz","shh-client-secret"};
    private static final String MESSAGE="DSH bridge exited 1 diagnostic=PF_BRIDGE_FAILURE=Error message=upstream 401: Authorization: Bearer "+SECRETS[0]
            +" key "+SECRETS[1]+" body {\"apiKey\":\""+SECRETS[2]+"\",\"model\":\"m\"} retry password="+SECRETS[3]
            +" proxy Basic "+SECRETS[4]+" access_token: "+SECRETS[5]+" \"client_secret\" : \""+SECRETS[6]+"\"\r\nnext line";

    @Test void m13TheReviewFailureLogMasksEveryCredential() {
        Logger logger=(Logger)LoggerFactory.getLogger(QuestionReviewService.class);
        var appender=new ListAppender<ILoggingEvent>();appender.start();logger.addAppender(appender);
        try {
            JdbcTemplate db=mock(JdbcTemplate.class,invocation->{
                if(invocation.getMethod().getName().equals("update"))return 0;
                throw new IllegalStateException(MESSAGE);
            });
            JobLease leases=mock(JobLease.class);
            when(leases.claim("job-1")).thenReturn(new JobLease.Claim("job-1",1,"claim","k","h",1,Duration.ofMinutes(5)));
            var reviews=new QuestionReviewService(db,null,new ObjectMapper(),leases,null,null,null,"dsh","success","review",true,0,300,
                    new PolicySnapshots(null,new ObjectMapper(),"../../packages/contracts"),new ReviewDraftContract(new ObjectMapper(),"../../packages/contracts"));
            reviews.run("job-1");
            verify(leases).fail(any(),anyString());
            List<String> lines=appender.list.stream().map(ILoggingEvent::getFormattedMessage).filter(line->line.startsWith("review_failed")).toList();
            assertEquals(1,lines.size(),appender.list.toString());
            String line=lines.getFirst();
            for(String secret:SECRETS)assertFalse(line.contains(secret),"secret in log: "+secret+" :: "+line);
            assertTrue(line.contains("Bearer ***"),line);
            assertTrue(line.contains("sk-***"),line);
            assertTrue(line.contains("\"apiKey\":\"***\""),line);
            assertTrue(line.contains("password=***"),line);
            assertTrue(line.contains("Basic ***"),line);
            assertFalse(line.contains("\r")||line.contains("\n"),"one line");
        } finally {logger.detachAppender(appender);}
    }

    @Test void redactorRules() {
        assertNull(LogRedactor.redact(null));
        assertEquals("plain text stays",LogRedactor.redact("plain text stays"));
        assertEquals("x-api-key: ***",LogRedactor.redact("x-api-key: abc123"));
        assertEquals("api key=***",LogRedactor.redact("api key=abc123"));
        assertEquals("{\"api_key\" : \"***\"}",LogRedactor.redact("{\"api_key\" : \"v\\\"q\"}"));
        assertEquals("{\"password\":\"***\"",LogRedactor.redact("{\"password\":\"cut-in-the-mid"),"a value cut by an earlier bound is still masked");
        assertEquals("PWD=***",LogRedactor.redact("PWD=s3cr3t"));
        assertEquals(400,LogRedactor.redact("a".repeat(5000)).length());
        assertEquals(10,LogRedactor.redact("Bearer abcdefghijkl",10).length());
        assertFalse(LogRedactor.redact("Bearer abcdefghijkl",10).contains("abcdef"));
        assertEquals("passed: true; bypass=1",LogRedactor.redact("passed: true; bypass=1"),"ordinary words are not masked");
    }
}
