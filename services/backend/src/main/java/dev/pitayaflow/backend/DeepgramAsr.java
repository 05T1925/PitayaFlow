package dev.pitayaflow.backend;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.io.InputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.Executors;
import java.util.concurrent.ExecutionException;
import java.util.function.BooleanSupplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Component;
import dev.pitayaflow.backend.credentials.OutboundHttpGateway;
import dev.pitayaflow.backend.credentials.OutboundUrlGuard;

/** Administrator configured prerecorded Deepgram v1 adapter; no user supplied URL or paid default. */
@Component
final class DeepgramAsr {
    private static final Logger log=LoggerFactory.getLogger(DeepgramAsr.class);
    static final long MAX_ASR_MILLIS=2_400_000;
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
                .POST(HttpRequest.BodyPublishers.ofFile(wav)).build();
            httpAttempts++;
            var future=outbound.sendAsync(request,HttpResponse.BodyHandlers.ofInputStream(),Duration.ofNanos(left));
            HttpResponse<InputStream> response;
            try {
                while(true) {
                    if(cancelled.getAsBoolean()) {
                        future.cancel(true);
                        throw new Failure("ASR_CANCELLED", httpAttempts);
                    }
                    left=until-System.nanoTime();
                    if(left<=0) {
                        future.cancel(true);
                        throw new Failure("ASR_TIMEOUT", httpAttempts);
                    }
                    try {
                        response=future.get(Math.min(250,Math.max(1,TimeUnit.NANOSECONDS.toMillis(left))),TimeUnit.MILLISECONDS);
                        break;
                    } catch(TimeoutException wait) {
                        /* Poll the durable claim while HTTP is in flight. */
                    }
                }
            } catch(Exception error) {
                future.cancel(true);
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
            return parse(readBounded(response.body(),until,cancelled,httpAttempts),mediaDurationMs,allowNoSpeech,httpAttempts);
        }
        throw new Failure("ASR_RETRY_EXHAUSTED", httpAttempts);
    }
    private static String readBounded(InputStream input,long until,BooleanSupplier cancelled,int httpAttempts) throws Exception {
        var reader=Executors.newVirtualThreadPerTaskExecutor();
        var work=reader.submit(()->readLimited(input,until,cancelled,httpAttempts));
        try{
            while(true){
                if(cancelled.getAsBoolean()) throw new Failure("ASR_CANCELLED", httpAttempts);
                long left=until-System.nanoTime();
                if(left<=0) throw new Failure("ASR_TIMEOUT", httpAttempts);
                try{return work.get(Math.min(250,Math.max(1,TimeUnit.NANOSECONDS.toMillis(left))),TimeUnit.MILLISECONDS);}
                catch(TimeoutException waiting){/* Poll the claim and deadline during response streaming. */}
                catch(ExecutionException error){
                    if(error.getCause() instanceof Exception cause) throw cause;
                    throw new Failure("ASR_NETWORK", httpAttempts);
                }
            }
        }finally{
            try{input.close();}
            catch(Exception closeError){log.debug("asr_input_close_skipped type={}",closeError.getClass().getSimpleName());}
            work.cancel(true);reader.shutdownNow();
        }
    }
    private static String readLimited(InputStream input,long until,BooleanSupplier cancelled,int httpAttempts) throws Exception {
        try(input;var output=new ByteArrayOutputStream()){
            byte[] buffer=new byte[8192];int total=0;
            long lastCancelCheck=System.nanoTime();
            final long cancelIntervalNanos=250_000_000L;
            for(int count;(count=input.read(buffer))!=-1;){
                long now=System.nanoTime();
                if(now-lastCancelCheck>=cancelIntervalNanos){
                    lastCancelCheck=now;
                    if(cancelled.getAsBoolean()) throw new Failure("ASR_CANCELLED", httpAttempts);
                }
                if(now>until) throw new Failure("ASR_TIMEOUT", httpAttempts);
                total+=count;
                if(total>8_000_000) throw new Failure("ASR_RESPONSE_SIZE", httpAttempts);
                output.write(buffer,0,count);
            }
            return output.toString(StandardCharsets.UTF_8);
        }
    }
    Result parse(String raw,long mediaDurationMs) throws Failure {return parse(raw,mediaDurationMs,false,1);}
    Result parse(String raw,long mediaDurationMs,boolean allowNoSpeech) throws Failure {return parse(raw,mediaDurationMs,allowNoSpeech,1);}
    Result parse(String raw,long mediaDurationMs,boolean allowNoSpeech,int httpAttempts) throws Failure {
        if(raw==null || raw.length()>8_000_000) throw new Failure("ASR_RESPONSE_SIZE", httpAttempts);
        JsonNode root;
        try{root=mapper.readTree(raw);}catch(Exception error){throw new Failure("ASR_MALFORMED", httpAttempts);}
        JsonNode utterances=root.path("results").path("utterances");
        if(!utterances.isArray() || (utterances.isEmpty() && !allowNoSpeech)) throw new Failure("ASR_UNTIMED", httpAttempts);
        if(utterances.size()>20_000) throw new Failure("ASR_RESPONSE_SIZE", httpAttempts);
        List<Segment> segments=new ArrayList<>();int index=0;
        for(JsonNode item:utterances) {
            JsonNode start=item.path("start"),end=item.path("end"),text=item.path("transcript");
            if(!start.isNumber() || !end.isNumber() || !text.isTextual()) throw new Failure("ASR_MALFORMED", httpAttempts);
            double a=start.doubleValue(),b=end.doubleValue();
            if(!Double.isFinite(a)||!Double.isFinite(b)||a<0||b<=a||b*1000>mediaDurationMs+250) throw new Failure("ASR_TIME_INVALID", httpAttempts);
            String value=text.textValue();
            if(value.isBlank()||value.length()>10_000) throw new Failure("ASR_TEXT_INVALID", httpAttempts);
            JsonNode speaker=item.path("speaker");
            String speakerId="unknown";
            if(!speaker.isMissingNode()&&!speaker.isNull()){
                if(!speaker.isIntegralNumber()||!speaker.canConvertToLong()||speaker.longValue()<0||speaker.longValue()>=1000) {
                    throw new Failure("ASR_SPEAKER_INVALID", httpAttempts);
                }
                speakerId="speaker-"+speaker.longValue();
            }
            JsonNode channel=item.path("channel");int track=0;
            if(!channel.isMissingNode()&&!channel.isNull()){
                if(!channel.isIntegralNumber()||!channel.canConvertToLong()||channel.longValue()<0||channel.longValue()>=32) {
                    throw new Failure("ASR_CHANNEL_INVALID", httpAttempts);
                }
                track=(int)channel.longValue();
            }
            JsonNode confidence=item.path("confidence");Double score=confidence.isNumber() && Double.isFinite(confidence.doubleValue()) && confidence.doubleValue()>=0 && confidence.doubleValue()<=1 ? confidence.doubleValue() : null;
            segments.add(new Segment("seg-"+String.format("%05d",++index),Math.round(a*1000),Math.round(b*1000),value,speakerId,track,score));
        }
        JsonNode metadata=root.path("metadata");
        Long providerDurationMs=parseProviderDurationMs(metadata.path("duration"));
        String providerRequestId=parseProviderRequestId(metadata.path("request_id"));
        String provider=localFixture && (endpoint.startsWith("http://127.0.0.1:") || endpoint.startsWith("http://localhost:")) ? "deepgram-fixture" : "deepgram";
        String parameters;
        try{parameters=mapper.writeValueAsString(java.util.Map.of("utterances",true,"diarize_model","latest","punctuate",true,
                "language",language,"language_hints",hints,"multichannel",multichannel,"track","first-audio"));}
        catch(Exception error){throw new Failure("ASR_CONFIG_INVALID", httpAttempts);}
        return new Result(List.copyOf(segments),raw,provider,model,parameters,
                Math.max(1, httpAttempts),providerDurationMs,providerRequestId);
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
