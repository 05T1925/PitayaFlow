package dev.pitayaflow.backend;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.io.InputStream;
import java.io.IOException;
import java.net.http.HttpHeaders;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.ExecutionException;
import java.util.function.BooleanSupplier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Component;
import dev.pitayaflow.backend.credentials.OutboundHttpGateway;
import dev.pitayaflow.backend.credentials.OutboundUrlGuard;

/** Administrator configured prerecorded Deepgram v1 adapter; no user supplied URL or paid default. */
@Component
final class DeepgramAsr {
    static final long MAX_ASR_MILLIS=2_400_000;
    private static final int MAX_RESPONSE_BYTES = 8_000_000;
    private static final int MAX_INITIAL_BYTES = 1_048_576;
    record Segment(String id,long startMs,long endMs,String text,String speakerId,int track,Double confidence) {}
    record Result(
            List<Segment> segments,
            String raw,
            String provider,
            String model,
            String parameters,
            int httpAttempts,
            @Nullable Long providerDurationMs,
            @Nullable String providerRequestId) {
        Result(List<Segment> segments, String raw, String provider, String model, String parameters) {
            this(segments, raw, provider, model, parameters, 1, null, null);
        }
    }
    static final class Failure extends Exception {
        final String code;
        final int httpAttempts;

        Failure(String code) {
            this(code, 0);
        }

        Failure(String code, int httpAttempts) {
            super(code);
            this.code = code;
            this.httpAttempts = Math.max(0, httpAttempts);
        }

        int httpAttempts() {
            return httpAttempts;
        }
    }
    private final ObjectMapper mapper;
    private final HttpClient client;
    private final OutboundHttpGateway outbound;
    private final String endpoint,key,model,language,hints;
    private final boolean localFixture,multichannel;
    @Autowired DeepgramAsr(ObjectMapper mapper,@Value("${pf.asr.endpoint:}") String endpoint,
            @Value("${pf.asr.api-key:}") String key,@Value("${pf.asr.model:nova-3}") String model,
            @Value("${pf.asr.allow-local-fixture:false}") boolean localFixture,
            @Value("${pf.asr.language:multi}") String language,
            @Value("${pf.asr.language-hints:zh,en}") String hints,
            @Value("${pf.asr.multichannel:false}") boolean multichannel,
            OutboundHttpGateway outboundGateway) {
        this.mapper=mapper;this.endpoint=endpoint;this.key=key;this.model=model;this.localFixture=localFixture;
        this.language=language;this.hints=hints;this.multichannel=multichannel;
        this.client=null;this.outbound=outboundGateway;
    }
    DeepgramAsr(ObjectMapper mapper,String endpoint,String key,String model,boolean localFixture){
        this(mapper,endpoint,key,model,localFixture,"multi","zh,en",false);
    }
    DeepgramAsr(ObjectMapper mapper,String endpoint,String key,String model,boolean localFixture,String language,String hints,boolean multichannel) {
        this.mapper=mapper;this.endpoint=endpoint;this.key=key;this.model=model;this.localFixture=localFixture;
        this.language=language;this.hints=hints;this.multichannel=multichannel;
        this.client=OutboundHttpGateway.newClient(Duration.ofSeconds(5));
        this.outbound=OutboundHttpGateway.withClient(new OutboundUrlGuard(localFixture),this.client);
    }
    boolean multichannel() { return multichannel; }
    boolean configured() { return !endpoint.isBlank() && !key.isBlank() && !model.isBlank(); }
    String configVersion() {
        try {
            byte[] value=MessageDigest.getInstance("SHA-256").digest((endpoint+"|"+model+"|"+key+"|"+language+"|"+hints+"|"+multichannel+"|utterances,diarize_model=latest,punctuate|v2").getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(value);
        } catch(Exception error) { throw new IllegalStateException(error); }
    }
    private URI uri() throws Failure {
        if(!configured()) throw new Failure("ASR_UNCONFIGURED");
        URI base;
        try {base=URI.create(endpoint);}catch(Exception error){throw new Failure("ASR_CONFIG_INVALID");}
        boolean loopback="127.0.0.1".equals(base.getHost()) || "localhost".equals(base.getHost());
        if(!"https".equals(base.getScheme()) && !(localFixture && loopback && "http".equals(base.getScheme()))) {
            throw new Failure("ASR_CONFIG_INVALID");
        }
        if(base.getUserInfo()!=null || base.getFragment()!=null || base.getQuery()!=null || !"/v1/listen".equals(base.getPath())) {
            throw new Failure("ASR_CONFIG_INVALID");
        }
        var supported=List.of("zh","zh-CN","zh-Hans","zh-HK","zh-TW","zh-Hant","en","en-US","en-GB");
        if(!"nova-3".equals(model)&&!"nova-3-general".equals(model))throw new Failure("ASR_MODEL_UNSUPPORTED");
        if(!"multi".equals(language)&&!supported.contains(language))throw new Failure("ASR_LANGUAGE_UNSUPPORTED");
        StringBuilder query=new StringBuilder(endpoint).append("?model=").append(URLEncoder.encode(model,StandardCharsets.UTF_8))
            .append("&language=").append(URLEncoder.encode(language,StandardCharsets.UTF_8))
            .append("&multichannel=").append(multichannel).append("&utterances=true&diarize_model=latest&punctuate=true");
        if(!hints.isBlank()){
            if(!"multi".equals(language))throw new Failure("ASR_HINTS_REQUIRE_MULTI");
            for(String hint:hints.split(",",-1)){
                if(!supported.contains(hint))throw new Failure("ASR_LANGUAGE_HINT_INVALID");
                query.append("&language_hint=").append(URLEncoder.encode(hint,StandardCharsets.UTF_8));
            }
        }
        return URI.create(query.toString());
    }
    void validateConfig() throws Failure {uri();}
    Result transcribe(Path wav,Duration budget,BooleanSupplier cancelled,long mediaDurationMs) throws Exception {
        return transcribe(wav,budget,cancelled,mediaDurationMs,false);
    }
    /**
     * PF-LV-10: {@code allowNoSpeech} lets a caller accept an explicit empty utterance list as "no speech"
     * (a silent lecture is a valid outcome for a public video). The interview path keeps it false, so an
     * empty list is still ASR_UNTIMED there. A response with no utterance list is untimed either way.
     */
    Result transcribe(Path wav,Duration budget,BooleanSupplier cancelled,long mediaDurationMs,boolean allowNoSpeech) throws Exception {
        URI url=uri();
        if(mediaDurationMs<=0 || mediaDurationMs>MAX_ASR_MILLIS) throw new Failure("ASR_DURATION_LIMIT");
        long until=System.nanoTime()+budget.toNanos();
        int httpAttempts=0;
        for(int attempt=0;attempt<3;attempt++) {
            if(cancelled.getAsBoolean()) throw new Failure("ASR_CANCELLED", httpAttempts);
            long left=until-System.nanoTime();
            if(left<=0) throw new Failure("ASR_TIMEOUT", httpAttempts);
            HttpRequest request=HttpRequest.newBuilder(url).timeout(Duration.ofNanos(left))
                .header("Authorization","Token "+key).header("Content-Type","audio/wav")
                .POST(OutboundHttpGateway.fileBody(wav)).build();
            httpAttempts++;
            var future=outbound.sendAsync(request,HttpResponse.BodyHandlers.ofInputStream(),Duration.ofNanos(left));
            HttpResponse<InputStream> response;
            try {
                while(true) {
                    if (cancelled.getAsBoolean()) throw new Failure("ASR_CANCELLED", httpAttempts);
                    left=until-System.nanoTime();
                    if (left <= 0) throw new Failure("ASR_TIMEOUT", httpAttempts);
                    try {
                        response=future.get(Math.min(250,Math.max(1,TimeUnit.NANOSECONDS.toMillis(left))),TimeUnit.MILLISECONDS);
                        break;
                    } catch(TimeoutException wait) {
                        /* Poll the durable claim while HTTP is in flight. */
                    }
                }
            } catch(Exception error) {
                OutboundHttpGateway.abandonStream(future);
                if(error instanceof Failure failure) throw failure;
                if(error instanceof ExecutionException execution
                        && execution.getCause() instanceof java.net.http.HttpTimeoutException) {
                    throw new Failure("ASR_TIMEOUT", httpAttempts);
                }
                throw new Failure("ASR_NETWORK", httpAttempts);
            }
            int status=response.statusCode();
            if(status==429 || status>=500) {
                response.body().close();
                if(attempt==2) throw new Failure("ASR_RETRY_EXHAUSTED", httpAttempts);
                for(int i=0;i<5*(attempt+1);i++) {
                    if(cancelled.getAsBoolean()) throw new Failure("ASR_CANCELLED", httpAttempts);
                    Thread.sleep(100);
                }
                continue;
            }
            if(status>=400) {
                response.body().close();
                throw new Failure("ASR_REJECTED_"+status, httpAttempts);
            }
            if(status!=200) {
                response.body().close();
                throw new Failure("ASR_HTTP_"+status, httpAttempts);
            }
            return parse(readBounded(response.body(), response.headers(), until, cancelled, httpAttempts),
                    mediaDurationMs, allowNoSpeech, httpAttempts);
        }
        throw new Failure("ASR_RETRY_EXHAUSTED", httpAttempts);
    }

    private static String readBounded(InputStream input, HttpHeaders headers, long until,
            BooleanSupplier cancelled, int httpAttempts) throws Exception {
        var work = new FutureTask<>(() -> readLimited(input, headers, until, cancelled, httpAttempts));
        try (input) {
            Thread.startVirtualThread(work);
            try {
                return awaitBody(work, until, cancelled, httpAttempts);
            } finally {
                work.cancel(true);
            }
        }
    }

    private static String awaitBody(FutureTask<String> work, long until, BooleanSupplier cancelled,
            int httpAttempts) throws Exception {
        while (true) {
            if (cancelled.getAsBoolean()) throw new Failure("ASR_CANCELLED", httpAttempts);
            long left = until - System.nanoTime();
            if (left <= 0) throw new Failure("ASR_TIMEOUT", httpAttempts);
            try {
                return work.get(Math.min(TimeUnit.MILLISECONDS.toNanos(250), left), TimeUnit.NANOSECONDS);
            } catch (TimeoutException waiting) {
                // Poll the claim even when the server stops sending bytes after the headers.
            } catch (ExecutionException error) {
                if (error.getCause() instanceof Exception cause) throw cause;
                throw new Failure("ASR_NETWORK", httpAttempts);
            }
        }
    }

    /** Content-Length guides the first allocation only. Unknown and understated lengths remain bounded. */
    private static int initialBytes(HttpHeaders headers) {
        try {
            return Math.clamp(headers.firstValueAsLong("Content-Length").orElse(0), 8192, MAX_INITIAL_BYTES);
        } catch (NumberFormatException invalidLength) {
            return 8192;
        }
    }

    private static String readLimited(InputStream input, HttpHeaders headers, long until,
            BooleanSupplier cancelled, int httpAttempts) throws Exception {
        // Keep one extra byte for the EOF check. Never truncate a JSON suffix at the declared length.
        byte[] bytes = new byte[initialBytes(headers) + 1];
        int total = 0;
        long lastCheck = System.nanoTime();
        while (true) {
            int read = input.read(bytes, total, bytes.length - total);
            long now = System.nanoTime();
            if (now - lastCheck >= TimeUnit.MILLISECONDS.toNanos(250)) {
                lastCheck = now;
                if (cancelled.getAsBoolean()) throw new Failure("ASR_CANCELLED", httpAttempts);
            }
            if (now > until) throw new Failure("ASR_TIMEOUT", httpAttempts);
            if (read < 0) break;
            total += read;
            if (total > MAX_RESPONSE_BYTES) throw new Failure("ASR_RESPONSE_SIZE", httpAttempts);
            if (total == bytes.length) bytes = Arrays.copyOf(bytes, Math.min(MAX_RESPONSE_BYTES + 1, total * 2));
        }
        return new String(bytes, 0, total, StandardCharsets.UTF_8);
    }
    Result parse(String raw,long mediaDurationMs) throws Failure {return parse(raw,mediaDurationMs,false,1);}
    Result parse(String raw,long mediaDurationMs,boolean allowNoSpeech) throws Failure {return parse(raw,mediaDurationMs,allowNoSpeech,1);}
    Result parse(String raw,long mediaDurationMs,boolean allowNoSpeech,int httpAttempts) throws Failure {
        if(raw==null || raw.length()>MAX_RESPONSE_BYTES) throw new Failure("ASR_RESPONSE_SIZE", httpAttempts);
        List<Segment> segments = null;
        JsonNode metadata = null;
        try (JsonParser parser = mapper.createParser(raw)) {
            if (parser.nextToken() != JsonToken.START_OBJECT) throw new Failure("ASR_MALFORMED", httpAttempts);
            while (parser.nextToken() == JsonToken.FIELD_NAME) {
                String name = parser.currentName();
                JsonToken value = parser.nextToken();
                if ("results".equals(name)) {
                    if (segments != null) throw new Failure("ASR_MALFORMED", httpAttempts);
                    if (value != JsonToken.START_OBJECT) throw new Failure("ASR_UNTIMED", httpAttempts);
                    segments = readSegments(parser, mediaDurationMs, httpAttempts);
                } else if ("metadata".equals(name)) {
                    if (metadata != null) throw new Failure("ASR_MALFORMED", httpAttempts);
                    if (value == JsonToken.START_OBJECT) {
                        metadata = readReceipt(parser, httpAttempts);
                    } else {
                        parser.skipChildren();
                        metadata = mapper.createObjectNode();
                    }
                } else {
                    parser.skipChildren();
                }
            }
            if (parser.nextToken() != null) throw new Failure("ASR_MALFORMED", httpAttempts);
        } catch (IOException malformed) {
            throw new Failure("ASR_MALFORMED", httpAttempts);
        }
        if (segments == null || (segments.isEmpty() && !allowNoSpeech)) throw new Failure("ASR_UNTIMED", httpAttempts);
        Long providerDurationMs = metadata == null ? null : parseProviderDurationMs(metadata.path("duration"));
        String providerRequestId = metadata == null ? null : parseProviderRequestId(metadata.path("request_id"));
        String provider=localFixture && (endpoint.startsWith("http://127.0.0.1:") || endpoint.startsWith("http://localhost:")) ? "deepgram-fixture" : "deepgram";
        String parameters;
        try{parameters=mapper.writeValueAsString(java.util.Map.of("utterances",true,"diarize_model","latest","punctuate",true,
                "language",language,"language_hints",hints,"multichannel",multichannel,"track","first-audio"));}
        catch(Exception error){throw new Failure("ASR_CONFIG_INVALID", httpAttempts);}
        return new Result(List.copyOf(segments),raw,provider,model,parameters,
                Math.max(1, httpAttempts),providerDurationMs,providerRequestId);
    }

    private static final Set<String> RECEIPT_FIELDS = Set.of("duration", "request_id");

    /** Keep the original response for the existing evidence contract, but never build trees of duplicate word arrays. */
    private List<Segment> readSegments(JsonParser parser, long mediaDurationMs, int httpAttempts)
            throws IOException, Failure {
        List<Segment> segments = new ArrayList<>();
        boolean found = false;
        while (parser.nextToken() == JsonToken.FIELD_NAME) {
            String name = parser.currentName();
            JsonToken value = parser.nextToken();
            if (!"utterances".equals(name)) {
                parser.skipChildren();
                continue;
            }
            if (value != JsonToken.START_ARRAY) throw new Failure("ASR_UNTIMED", httpAttempts);
            if (found) throw new Failure("ASR_MALFORMED", httpAttempts);
            found = true;
            while (parser.nextToken() != JsonToken.END_ARRAY) {
                if (segments.size() >= 20_000) throw new Failure("ASR_RESPONSE_SIZE", httpAttempts);
                if (parser.currentToken() != JsonToken.START_OBJECT) throw new Failure("ASR_MALFORMED", httpAttempts);
                segments.add(readSegment(parser, segments.size() + 1, mediaDurationMs, httpAttempts));
            }
        }
        if (!found) throw new Failure("ASR_UNTIMED", httpAttempts);
        return segments;
    }

    private JsonNode readReceipt(JsonParser parser, int httpAttempts) throws IOException, Failure {
        var selected = mapper.createObjectNode();
        while (parser.nextToken() == JsonToken.FIELD_NAME) {
            String name = parser.currentName();
            JsonToken value = parser.nextToken();
            if (RECEIPT_FIELDS.contains(name)) {
                if (selected.has(name)) throw new Failure("ASR_MALFORMED", httpAttempts);
                if (value.isScalarValue()) selected.set(name, mapper.readTree(parser));
                else selected.putObject(name); // Preserve the type mismatch instead of treating it as missing.
            }
            parser.skipChildren();
        }
        return selected;
    }

    private static final int START = 1, END = 2, TEXT = 4, SPEAKER = 8, CHANNEL = 16, CONFIDENCE = 32;

    /** Consume each scalar once, retaining duplicate checks even for explicit nulls. */
    private static Segment readSegment(JsonParser parser, int index, long mediaDurationMs, int httpAttempts)
            throws IOException, Failure {
        int seen = 0, times = 0;
        double from = 0, to = 0;
        String text = null;
        int speaker = -1, track = 0;
        Double score = null;
        while (parser.nextToken() == JsonToken.FIELD_NAME) {
            int field = switch (parser.currentName()) {
                case "start" -> START;
                case "end" -> END;
                case "transcript" -> TEXT;
                case "speaker" -> SPEAKER;
                case "channel" -> CHANNEL;
                case "confidence" -> CONFIDENCE;
                default -> 0;
            };
            JsonToken token = parser.nextToken();
            if ((seen & field) != 0) throw new Failure("ASR_MALFORMED", httpAttempts);
            seen |= field;
            if (field == START && token.isNumeric()) {
                from = parser.getDoubleValue();
                times++;
            } else if (field == END && token.isNumeric()) {
                to = parser.getDoubleValue();
                times++;
            } else if (field == TEXT && token == JsonToken.VALUE_STRING) {
                text = parser.getText();
            } else if (field == SPEAKER && token != JsonToken.VALUE_NULL) {
                speaker = smallUnsignedInt(parser, token, 1000);
            } else if (field == CHANNEL && token != JsonToken.VALUE_NULL) {
                track = smallUnsignedInt(parser, token, 32);
            } else if (field == CONFIDENCE && token.isNumeric()) {
                double value = parser.getDoubleValue();
                if (value >= 0 && value <= 1) score = value;
            }
            parser.skipChildren();
        }
        if (times != 2 || text == null) throw new Failure("ASR_MALFORMED", httpAttempts);
        if (!Double.isFinite(from) || !Double.isFinite(to) || from < 0 || to <= from || to * 1000 > mediaDurationMs + 250) {
            throw new Failure("ASR_TIME_INVALID", httpAttempts);
        }
        if (text.isBlank() || text.length() > 10_000) throw new Failure("ASR_TEXT_INVALID", httpAttempts);
        if (speaker >= 1000) throw new Failure("ASR_SPEAKER_INVALID", httpAttempts);
        if (track >= 32) throw new Failure("ASR_CHANNEL_INVALID", httpAttempts);
        String ordinal = Integer.toString(index); // 1..20,000, always five ASCII digits on the wire
        return new Segment("seg-" + "0".repeat(5 - ordinal.length()) + ordinal, Math.round(from * 1000),
                Math.round(to * 1000), text, speaker < 0 ? "unknown" : "speaker-" + speaker, track, score);
    }

    /** Out-of-range sentinel defers failures until after structural and required-field validation. */
    private static int smallUnsignedInt(JsonParser parser, JsonToken token, int exclusiveLimit) throws IOException {
        if (token != JsonToken.VALUE_NUMBER_INT || parser.getNumberType() != JsonParser.NumberType.INT) {
            return exclusiveLimit;
        }
        int value = parser.getIntValue();
        return value >= 0 && value < exclusiveLimit ? value : exclusiveLimit;
    }

    @Nullable
    private static Long parseProviderDurationMs(JsonNode durationNode) {
        if (!durationNode.isNumber()) {
            return null;
        }
        double durationSec = durationNode.doubleValue();
        if (!Double.isFinite(durationSec) || durationSec < 0.0) {
            return null;
        }
        return Math.round(durationSec * 1000.0);
    }

    @Nullable
    private static String parseProviderRequestId(JsonNode requestIdNode) {
        if (!requestIdNode.isTextual()) {
            return null;
        }
        String value = requestIdNode.textValue().trim();
        if (value.isEmpty() || value.length() > 128 || !value.matches("[A-Za-z0-9._:-]{1,128}")) {
            return null;
        }
        return value;
    }
}
