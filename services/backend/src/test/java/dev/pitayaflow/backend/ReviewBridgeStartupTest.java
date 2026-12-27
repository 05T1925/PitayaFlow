package dev.pitayaflow.backend;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.web.servlet.DispatcherServletAutoConfiguration;
import org.springframework.boot.autoconfigure.web.servlet.ServletWebServerFactoryAutoConfiguration;
import org.springframework.boot.autoconfigure.web.servlet.WebMvcAutoConfiguration;
import org.springframework.boot.web.servlet.ServletRegistrationBean;
import org.springframework.boot.web.servlet.context.ServletWebServerApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.core.env.Environment;
import org.springframework.test.util.ReflectionTestUtils;

/** Forked real Spring/Tomcat startups. No DB, DSH, provider or private configuration is loaded. */
class ReviewBridgeStartupTest {
    @ParameterizedTest @ValueSource(strings={"review","review-live"})
    void configuredZeroFailsEvenWhenTheOsCanBindAPort(String mode) throws Exception {
        ProbeResult result=run(mode,0,"SERVLET");
        assertEquals(1,result.exit(),result.output());
        assertTrue(result.output().contains("PF-REVIEW-BRIDGE-PORT"),result.output());
    }

    @Test void noWebServerFails() throws Exception {
        ProbeResult result=run("review",18089,"NONE");
        assertEquals(1,result.exit(),result.output());
        assertTrue(result.output().contains("PF-REVIEW-BRIDGE-PORT"),result.output());
    }

    @Test void positivePortUsesOnlyTheActualProcessAndNeverTheConfiguredForeignBridge() throws Exception {
        int port;
        try(ServerSocket available=new ServerSocket(0)){port=available.getLocalPort();}
        ProbeResult result=run("review-live",port,"SERVLET");
        assertEquals(0,result.exit(),result.output());
        assertTrue(result.output().contains("configured="+port+" actual="+port+" same_process=true"),result.output());
    }

    private record ProbeResult(int exit,String output) {}

    private static ProbeResult run(String mode,int port,String web) throws Exception {
        Path directory=Path.of(System.getProperty("pf.practice.evidence","target/practice-port-probes"));
        Files.createDirectories(directory);
        Path log=directory.resolve("port-"+mode+"-"+(port==0?"zero":web.equals("NONE")?"none":"positive")+".txt");
        String classpath=System.getProperty("surefire.test.class.path",System.getProperty("java.class.path"));
        // PF-MR2-01: the forked JVM inherits the console encoding, so on Windows it writes GBK while
        // Files.readString expects UTF-8 — the reader then throws MalformedInput and reports an error
        // that has nothing to do with the startup assertion under test. Pin both sides to UTF-8.
        ProcessBuilder command=new ProcessBuilder(Path.of(System.getProperty("java.home"),"bin","java").toString(),
                "-Dstdout.encoding=UTF-8","-Dstderr.encoding=UTF-8","-Dfile.encoding=UTF-8",
                "-cp",classpath,Probe.class.getName(),mode,Integer.toString(port),web);
        command.environment().remove("PF_MODEL_API_KEY");
        command.environment().remove("PF_LIVE");
        command.environment().remove("PF_DB_PASSWORD");
        command.environment().remove("PF_DB_URL");
        Process process=command.redirectErrorStream(true).redirectOutput(log.toFile()).start();
        try {
            assertTrue(process.waitFor(45,TimeUnit.SECONDS),"startup probe timed out: "+log);
            String output=Files.readString(log);
            System.out.println("PF_PORT_RUN "+mode+" configured="+port+" web="+web+" exit="+process.exitValue()+" log="+log.getFileName());
            return new ProbeResult(process.exitValue(),output);
        } finally {
            if(process.isAlive()){process.destroyForcibly();process.waitFor();}
        }
    }

    @SpringBootConfiguration(proxyBeanMethods=false)
    @Import({ServletWebServerFactoryAutoConfiguration.class,DispatcherServletAutoConfiguration.class,WebMvcAutoConfiguration.class})
    public static class Probe {
        public static void main(String[] args) {
            SpringApplication application=new SpringApplication(Probe.class);
            application.setWebApplicationType(WebApplicationType.valueOf(args[2]));
            try(var context=application.run("--server.port="+args[1],"--pf.review.mode="+args[0],
                    "--spring.config.location=optional:classpath:/practice-probe-no-config.properties",
                    "--pf.agent.bridge-url=http://127.0.0.1:1","--spring.main.banner-mode=off",
                    "--logging.level.root=WARN","--logging.level.org.springframework.boot.web.embedded.tomcat=INFO")) {
                int actual=((ServletWebServerApplicationContext)context).getWebServer().getPort();
                String bridge=ReflectionTestUtils.invokeMethod(context.getBean(QuestionReviewService.class),"reviewBridgeUrl");
                var response=HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build().send(
                        HttpRequest.newBuilder(URI.create(bridge+"/probe")).timeout(Duration.ofSeconds(3)).GET().build(),
                        HttpResponse.BodyHandlers.ofString());
                boolean own=response.statusCode()==200&&Long.toString(ProcessHandle.current().pid()).equals(response.body());
                if(!own||!bridge.equals("http://127.0.0.1:"+actual))throw new IllegalStateException("bridge did not reach this process");
                System.out.println("PF_PORT_PROBE mode="+args[0]+" configured="+args[1]+" actual="+actual+" same_process="+own);
            } catch(Exception error) {
                System.err.println("PF_PORT_PROBE_FAILURE "+error.getMessage());
                System.exit(1);
            }
        }

        @Bean QuestionReviewService reviews(Environment env) {
            ObjectMapper mapper=new ObjectMapper();
            return new QuestionReviewService(null,null,mapper,null,null,null,null,"fixed-dsh","success",
                    env.getRequiredProperty("pf.review.mode"),true,0,300,
                    new PolicySnapshots(null,mapper,"../../packages/contracts"),new ReviewDraftContract(mapper,"../../packages/contracts"));
        }

        @Bean ServletRegistrationBean<HttpServlet> probeEndpoint() {
            return new ServletRegistrationBean<>(new HttpServlet(){
                @Override protected void doGet(HttpServletRequest request,HttpServletResponse response) throws IOException {
                    response.getWriter().write(Long.toString(ProcessHandle.current().pid()));
                }
            },"/probe");
        }
    }
}
