package dev.pitayaflow.backend;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.pitayaflow.backend.credentials.OutboundHttpGateway;
import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.net.http.HttpHeaders;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.io.TempDir;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

class DeepgramAsrTest {
    static final String RESPONSE="""
        {"results":{"utterances":[
          {"start":0.2,"end":1.5,"transcript":"hello","speaker":0,"channel":0,"confidence":0.9},
          {"start":1.0,"end":2.0,"transcript":"overlap","speaker":1,"channel":1},
          {"start":2.1,"end":2.6,"transcript":"unknown"}
        ]}}
        """;
    DeepgramAsr adapter(){return new DeepgramAsr(new ObjectMapper(),"https://api.deepgram.com/v1/listen","test","nova-3",false);}
    @Test void timedOverlappingAndUnknownSpeakerRemainExplicit() throws Exception {
        var result=adapter().parse(RESPONSE,3000);
        assertEquals(3,result.segments().size());assertEquals(200,result.segments().getFirst().startMs());
        assertEquals("speaker-1",result.segments().get(1).speakerId());assertEquals(1,result.segments().get(1).track());
        assertNull(result.segments().get(1).confidence());assertEquals("unknown",result.segments().get(2).speakerId());
        assertEquals("ASR_SPEAKER_INVALID",assertThrows(DeepgramAsr.Failure.class,()->adapter().parse(RESPONSE.replace("\"speaker\":1","\"speaker\":4294967297"),3000)).code);
        assertEquals("ASR_CHANNEL_INVALID",assertThrows(DeepgramAsr.Failure.class,()->adapter().parse(RESPONSE.replace("\"channel\":1","\"channel\":18446744073709551616"),3000)).code);
    }
    @Test void malformedAndUntimedCannotMasqueradeAsTranscript() {
        var missing=new DeepgramAsr(new ObjectMapper(),"","","nova-3",false);
        assertFalse(missing.configured());
        assertEquals("ASR_UNCONFIGURED",assertThrows(DeepgramAsr.Failure.class,()->missing.transcribe(
                java.nio.file.Path.of("unused"),Duration.ofSeconds(1),()->false,3000)).code);
        var unsafe=new DeepgramAsr(new ObjectMapper(),"http://example.com/v1/listen","test","nova-3",false);
        assertEquals("ASR_CONFIG_INVALID",assertThrows(DeepgramAsr.Failure.class,()->unsafe.transcribe(
                java.nio.file.Path.of("unused"),Duration.ofSeconds(1),()->false,3000)).code);
        assertEquals("ASR_MALFORMED",assertThrows(DeepgramAsr.Failure.class,()->adapter().parse("{",3000)).code);
        assertEquals("ASR_UNTIMED",assertThrows(DeepgramAsr.Failure.class,()->adapter().parse("{\"results\":{\"channels\":[{\"alternatives\":[{\"transcript\":\"text only\"}]}]}}",3000)).code);
        assertEquals("ASR_MALFORMED",assertThrows(DeepgramAsr.Failure.class,()->adapter().parse("{\"results\":{\"utterances\":[{\"end\":1,\"transcript\":\"x\"}]}}",3000)).code);
        assertEquals("ASR_TIME_INVALID",assertThrows(DeepgramAsr.Failure.class,()->adapter().parse(RESPONSE,1000)).code);
    }
    @Test void httpSerializationAndRetryClasses() throws Exception {
        var file=Files.createTempFile("pf-asr-protocol-",".wav");Files.write(file,new byte[]{1,2,3});
        var server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);var calls=new AtomicInteger();
        server.createContext("/v1/listen",exchange->{
            int call=calls.incrementAndGet();
            assertEquals("Token fixture-key",exchange.getRequestHeaders().getFirst("Authorization"));
            assertEquals("audio/wav",exchange.getRequestHeaders().getFirst("Content-Type"));
            assertTrue(exchange.getRequestURI().getQuery().contains("utterances=true"));
            assertTrue(exchange.getRequestURI().getQuery().contains("language=multi"));
            assertTrue(exchange.getRequestURI().getQuery().contains("multichannel=false"));
            assertTrue(exchange.getRequestURI().getQuery().contains("language_hint=zh&language_hint=en"));
            assertArrayEquals(new byte[]{1,2,3},exchange.getRequestBody().readAllBytes());
            int status=call==1?429:call==2?503:200;byte[] body=(status==200?RESPONSE:"{}").getBytes(java.nio.charset.StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(status,body.length);try(var output=exchange.getResponseBody()){output.write(body);}
        });server.start();
        try {
            var asr=new DeepgramAsr(new ObjectMapper(),"http://127.0.0.1:"+server.getAddress().getPort()+"/v1/listen","fixture-key","nova-3",true);
            assertEquals(3,asr.transcribe(file,Duration.ofSeconds(8),()->false,3000).segments().size());assertEquals(3,calls.get());
            assertTrue(asr.parse(RESPONSE,3000).parameters().contains("\"multichannel\":false"));
            assertNotEquals(asr.configVersion(),new DeepgramAsr(new ObjectMapper(),"http://127.0.0.1:"+server.getAddress().getPort()+"/v1/listen","fixture-key","nova-3",true,"multi","zh,en",true).configVersion());
            assertNotEquals(asr.configVersion(),new DeepgramAsr(new ObjectMapper(),"http://127.0.0.1:"+server.getAddress().getPort()+"/v1/listen","fixture-key","nova-3",true,"zh","",false).configVersion());
        } finally {server.stop(0);Files.deleteIfExists(file);}
    }
    @Test void durationWithinFortyMinuteLimitIsAccepted() throws Exception {
        var file=Files.createTempFile("pf-asr-duration-", ".wav");Files.write(file,new byte[]{1,2,3});
        var server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        server.createContext("/v1/listen",exchange->{exchange.getRequestBody().readAllBytes();byte[] body=RESPONSE.getBytes(java.nio.charset.StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200,body.length);try(var output=exchange.getResponseBody()){output.write(body);}});server.start();
        try {
            var asr=new DeepgramAsr(new ObjectMapper(),"http://127.0.0.1:"+server.getAddress().getPort()+"/v1/listen","fixture-key","nova-3",true);
            assertEquals(3,asr.transcribe(file,Duration.ofSeconds(3),()->false,2_100_000).segments().size());
        } finally {server.stop(0);Files.deleteIfExists(file);}
    }
    @Test void durationBeyondFortyMinuteLimitIsRejectedBeforeRequest() {
        assertEquals("ASR_DURATION_LIMIT",assertThrows(DeepgramAsr.Failure.class,()->adapter().transcribe(
                java.nio.file.Path.of("unused"),Duration.ofSeconds(1),()->false,4_000_000)).code);
    }
    @Test void unsupportedModelAndLanguageStrategyFailBeforeExternalCall() {
        var unsupported=new DeepgramAsr(new ObjectMapper(),"https://api.deepgram.com/v1/listen","test","nova-2",false,"multi","zh,en",true);
        assertEquals("ASR_MODEL_UNSUPPORTED",assertThrows(DeepgramAsr.Failure.class,unsupported::validateConfig).code);
        var badHints=new DeepgramAsr(new ObjectMapper(),"https://api.deepgram.com/v1/listen","test","nova-3",false,"zh","en",true);
        assertEquals("ASR_HINTS_REQUIRE_MULTI",assertThrows(DeepgramAsr.Failure.class,badHints::validateConfig).code);
    }
    @Test void fourHundredIsNotRetriedAndCancellationIsObserved() throws Exception {
        var file=Files.createTempFile("pf-asr-protocol-",".wav");Files.write(file,new byte[]{1});
        var server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);var calls=new AtomicInteger();
        server.createContext("/v1/listen",exchange->{calls.incrementAndGet();exchange.getRequestBody().readAllBytes();exchange.sendResponseHeaders(400,-1);exchange.close();});server.start();
        try {
            var asr=new DeepgramAsr(new ObjectMapper(),"http://127.0.0.1:"+server.getAddress().getPort()+"/v1/listen","fixture-key","nova-3",true);
            assertEquals("ASR_REJECTED_400",assertThrows(DeepgramAsr.Failure.class,()->asr.transcribe(file,Duration.ofSeconds(3),()->false,3000)).code);
            assertEquals(1,calls.get());
            assertEquals("ASR_CANCELLED",assertThrows(DeepgramAsr.Failure.class,()->asr.transcribe(file,Duration.ofSeconds(3),()->true,3000)).code);
            assertEquals(1,calls.get());
        } finally {server.stop(0);Files.deleteIfExists(file);}
    }
    @Test void inFlightDeadlineCancelsRequest() throws Exception {
        var file=Files.createTempFile("pf-asr-timeout-",".wav");Files.write(file,new byte[]{1,2,3});
        var entered=new CountDownLatch(1);var release=new CountDownLatch(1);
        var server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        server.createContext("/v1/listen",exchange->{exchange.getRequestBody().readAllBytes();entered.countDown();
            try{release.await(3,TimeUnit.SECONDS);}catch(InterruptedException error){Thread.currentThread().interrupt();}
            try{exchange.sendResponseHeaders(200,-1);}catch(Exception responseError){/* fixed-length response: headers already sent */}exchange.close();});server.start();
        try {
            var asr=new DeepgramAsr(new ObjectMapper(),"http://127.0.0.1:"+server.getAddress().getPort()+"/v1/listen","fixture-key","nova-3",true);
            assertEquals("ASR_TIMEOUT",assertThrows(DeepgramAsr.Failure.class,()->asr.transcribe(file,Duration.ofMillis(400),()->false,3000)).code);
            assertTrue(entered.await(2,TimeUnit.SECONDS));
        } finally {release.countDown();server.stop(0);Files.deleteIfExists(file);}
    }
    @Test void onlyTimedRowsDriveSegmentsAndRawAndReceiptRemainIntact() throws Exception {
        String raw = """
                {"results":{"channels":[{"alternatives":[{"words":[{"speaker":99,"word":"ignored"}]}]}],
                 "utterances":[{"words":[{"transcript":"ignored"}],"channel":2,"start":0.125,
                    "end":1.5,"transcript":"example","confidence":0.91,"speaker":4}]},
                 "metadata":{"models":[{"duration":38}],"duration":1.56,"request_id":"fixture-31"}}
                """;
        var result = adapter().parse(raw, 2_000L, true, 3);
        assertEquals(raw, result.raw());
        assertEquals(3, result.httpAttempts());
        assertEquals(1_560L, result.providerDurationMs());
        assertEquals("fixture-31", result.providerRequestId());
        assertEquals(java.util.List.of(new DeepgramAsr.Segment(
                "seg-00001", 125L, 1_500L, "example", "speaker-4", 2, 0.91)), result.segments());
    }

    @Test void projectionCannotHideMalformedRowsOrConfuseSilenceWithUntimedContent() throws Exception {
        var asr = adapter();
        String silent = "{\"results\":{\"utterances\":[]}}";
        assertTrue(asr.parse(silent, 3_000L, true).segments().isEmpty());
        assertEquals("ASR_UNTIMED", assertThrows(DeepgramAsr.Failure.class,
                () -> asr.parse(silent, 3_000L, false)).code);
        assertEquals("ASR_UNTIMED", assertThrows(DeepgramAsr.Failure.class,
                () -> asr.parse("{\"results\":{\"channels\":[{\"utterances\":[]}]}}", 3_000L, true)).code);
        for (String malformed : java.util.List.of(silent + "{}", "{\"results\":{\"utterances\":[null]}}",
                "{\"results\":{\"utterances\":[],\"utterances\":[]}}", RESPONSE.replace("\"end\":1.5", "\"end\":1,\"end\":1.5"),
                RESPONSE.replace("\"end\":1.5", "\"end\":{}"), RESPONSE.replace("\"end\":1.5", "\"end\":1.5,\"words\":[}"))) {
            var error = assertThrows(DeepgramAsr.Failure.class, () -> asr.parse(malformed, 3_000L, true, 2));
            assertEquals("ASR_MALFORMED", error.code);
            assertEquals(2, error.httpAttempts());
        }
        assertEquals("ASR_SPEAKER_INVALID", assertThrows(DeepgramAsr.Failure.class,
                () -> asr.parse(RESPONSE.replace("\"speaker\":1", "\"speaker\":[]"), 3_000L, true)).code);
    }

    @Test void oversizedArrayIsRejectedAtTheFirstExcessRowWithAttemptCount() {
        String row = "{\"start\":0,\"end\":1,\"transcript\":\"x\"}";
        String raw = "{\"results\":{\"utterances\":[" + (row + ",").repeat(20_000) + row + "]}}";
        var asr = adapter();
        var error = assertThrows(DeepgramAsr.Failure.class, () -> asr.parse(raw, 3_000L, true, 2));
        assertEquals("ASR_RESPONSE_SIZE", error.code);
        assertEquals(2, error.httpAttempts());
    }

    @Test void boundedResponseCountsActualUtf8BytesEvenWithBadLengthHints(@TempDir Path dir) throws Exception {
        Path file = Files.write(dir.resolve("fixture.wav"), new byte[]{1});
        String sample = RESPONSE.replace("hello", "语音");
        byte[] text = sample.getBytes(StandardCharsets.UTF_8);
        byte[] bytes = Arrays.copyOf(text, 8_000_000);
        Arrays.fill(bytes, text.length, bytes.length, (byte) ' ');
        var exact = viaGateway(file, bytes, Map.of("Content-Length", List.of("1")));
        assertEquals("语音", exact.segments().getFirst().text());
        assertEquals(8_000_000, exact.raw().getBytes(StandardCharsets.UTF_8).length);
        var over = Arrays.copyOf(bytes, bytes.length + 1);
        over[bytes.length] = ' ';
        var failure = assertThrows(DeepgramAsr.Failure.class, () -> viaGateway(file, over, Map.of()));
        assertEquals("ASR_RESPONSE_SIZE", failure.code);
        assertEquals(1, failure.httpAttempts());
    }

    @Test void responseMustReachEofAndRejectTrailingValues(@TempDir Path dir) throws Exception {
        Path file = Files.write(dir.resolve("fixture.wav"), new byte[]{1});
        byte[] tail = (RESPONSE + " ".repeat(10_000) + "{}").getBytes(StandardCharsets.UTF_8);
        var failure = assertThrows(DeepgramAsr.Failure.class,
                () -> viaGateway(file, tail, Map.of("Content-Length", List.of("" + RESPONSE.length()))));
        assertEquals("ASR_MALFORMED", failure.code);
        assertEquals(1, failure.httpAttempts());
        assertEquals(RESPONSE, viaGateway(file, RESPONSE.getBytes(StandardCharsets.UTF_8),
                Map.of("Content-Length", List.of("99999999999999999999999999"))).raw());
    }

    private static DeepgramAsr.Result viaGateway(Path file, byte[] bytes, Map<String, List<String>> headers)
            throws Exception {
        return viaStream(file, new ByteArrayInputStream(bytes), headers, () -> false);
    }

    @Test void closeFailureAfterReadingIsNotTreatedAsSuccess(@TempDir Path dir) throws Exception {
        Path file = Files.write(dir.resolve("fixture.wav"), new byte[]{1});
        var closes = new AtomicInteger();
        var body = new ByteArrayInputStream(RESPONSE.getBytes(StandardCharsets.UTF_8)) {
            @Override public void close() throws java.io.IOException {
                closes.incrementAndGet();
                throw new java.io.IOException("fixture close failure");
            }
        };
        assertThrows(java.io.IOException.class, () -> viaStream(file, body, Map.of(), () -> false));
        assertEquals(1, closes.get());
    }

    @Test void lostClaimAfterHeadersClosesABlockedReader(@TempDir Path dir) throws Exception {
        var started = new CountDownLatch(1);
        var closed = new CountDownLatch(1);
        var stream = new InputStream() {
            @Override public int read() throws java.io.IOException {
                started.countDown();
                try {
                    if (!closed.await(3, TimeUnit.SECONDS)) throw new java.io.IOException("fixture read timeout");
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new java.io.IOException(interrupted);
                }
                return -1;
            }
            @Override public void close() { closed.countDown(); }
        };
        Path file = Files.write(dir.resolve("fixture.wav"), new byte[]{1});
        var failure = assertThrows(DeepgramAsr.Failure.class, () -> viaStream(file, stream, Map.of(),
                () -> started.getCount() == 0L));
        assertEquals("ASR_CANCELLED", failure.code);
        assertEquals(1, failure.httpAttempts());
        assertEquals(0, closed.getCount());
    }

    private static DeepgramAsr.Result viaStream(Path file, InputStream stream, Map<String, List<String>> headers,
            java.util.function.BooleanSupplier cancelled) throws Exception {
        var gateway = mock(OutboundHttpGateway.class);
        HttpResponse<InputStream> response = mock();
        when(response.statusCode()).thenReturn(200);
        when(response.headers()).thenReturn(HttpHeaders.of(headers, (name, value) -> true));
        when(response.body()).thenReturn(stream);
        when(gateway.<InputStream>sendAsync(any(), any(), any())).thenReturn(CompletableFuture.completedFuture(response));
        var asr = new DeepgramAsr(new ObjectMapper(), "http://127.0.0.1:1/v1/listen", "fixture", "nova-3",
                true, "multi", "zh,en", false, gateway);
        return asr.transcribe(file, Duration.ofSeconds(5), cancelled, 3_000L, true);
    }

    @Test void tokenProjectionPreservesNullsBoundsAndStrictIntegers() throws Exception {
        var asr = adapter();
        String raw = RESPONSE.replace("\"speaker\":0,\"channel\":0,\"confidence\":0.9",
                "\"speaker\":999,\"channel\":31,\"confidence\":1e300")
                .replace("\"speaker\":1,\"channel\":1", "\"speaker\":null,\"channel\":null");
        var segments = asr.parse(raw, 3_000L).segments();
        assertEquals("speaker-999", segments.getFirst().speakerId());
        assertEquals(31, segments.getFirst().track());
        assertNull(segments.getFirst().confidence());
        assertEquals("unknown", segments.get(1).speakerId());
        assertEquals(0, segments.get(1).track());
        for (String field : List.of("speaker", "channel", "confidence", "start", "end", "transcript")) {
            String key = "\"" + field + "\":";
            var error = assertThrows(DeepgramAsr.Failure.class,
                    () -> asr.parse(RESPONSE.replace(key, key + "null," + key), 3_000L, true, 2));
            assertEquals("ASR_MALFORMED", error.code);
            assertEquals(2, error.httpAttempts());
        }
        for (String value : List.of("1.0", "-1", "1000", "\"1\"", "false")) {
            assertEquals("ASR_SPEAKER_INVALID", assertThrows(DeepgramAsr.Failure.class,
                    () -> asr.parse(raw.replace("\"speaker\":999", "\"speaker\":" + value), 3_000L)).code);
            assertEquals("ASR_CHANNEL_INVALID", assertThrows(DeepgramAsr.Failure.class,
                    () -> asr.parse(raw.replace("\"channel\":31", "\"channel\":" + value), 3_000L)).code);
        }
    }
}
