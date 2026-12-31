package dev.pitayaflow.backend;

import dev.pitayaflow.backend.observability.PitayaMetrics;
import jakarta.servlet.http.HttpServletRequest;
import java.util.List;
import java.util.Map;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.lang.Nullable;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;

@RestController
@ConditionalOnProperty(name="pf.role",havingValue="api",matchIfMissing=true)
@RequestMapping({"/api/v1/videos", "/api/v1/public/videos"})
final class PublicVideoController {
    record Version(long sourceVersion) {}
    record SegmentInput(long sourceVersion,long startMs,long endMs,String sourceType,String text,boolean synthetic,@Nullable String origin) {}
    /** PF-S3-03: clientEventId is required (a UUID chosen by the client per send; a resend repeats it). */
    record DanmuInput(long sourceVersion,long playbackMs,String text,String clientEventId,@Nullable String color,@Nullable String mode) {}
    record DanmuReportInput(String reason) {}
    record BatchDanmuInput(long sourceVersion, long playbackMs, String text, String clientEventId,
            @Nullable String color, @Nullable String mode) {}
    record Question(long sourceVersion,String question) {}
    record CaptionImport(long sourceVersion, String origin, String lang, String format, String content) {}
    private final PublicVideoService videos;
    private final VideoLearningService learning;
    @Nullable
    private final DanmuMicroBatchService microBatch;
    @Nullable
    private final PitayaMetrics metrics;
    @Nullable
    private final PlaybackStreams playback;

    @Autowired
    PublicVideoController(PublicVideoService videos, VideoLearningService learning, @Nullable PitayaMetrics metrics,
            @Nullable DanmuMicroBatchService microBatch, PlaybackStreams playback) {
        this.videos=videos;this.learning=learning;this.metrics=metrics;this.microBatch=microBatch;
        this.playback = playback;
    }
    PublicVideoController(PublicVideoService videos, VideoLearningService learning, @Nullable PitayaMetrics metrics,
            @Nullable DanmuMicroBatchService microBatch) {
        this(videos, learning, metrics, microBatch, null);
    }
    PublicVideoController(PublicVideoService videos,VideoLearningService learning,@Nullable PitayaMetrics metrics){
        this(videos,learning,metrics,null);
    }
    PublicVideoController(PublicVideoService videos,VideoLearningService learning){this(videos,learning,null,null);}
    private static long user(HttpServletRequest request) {
        if (request.getAttribute("pf_user_id") instanceof Number viewer && viewer.longValue() > 0) {
            return viewer.longValue();
        }
        throw ApiError.unauthorized();
    }

    /**
     * PF-S3-02: newest first, 100 per page. The body stays a JSON array so older clients keep working;
     * the cursor travels in headers: X-Has-More, and when it is true X-Next-Before-Created-At and
     * X-Next-Before-Id to pass back as beforeCreatedAt / beforeId.
     */
    @GetMapping ResponseEntity<List<Map<String,Object>>> list(@RequestParam(required=false) String beforeCreatedAt,
            @RequestParam(required=false) String beforeId){
        return paged(videos.publishedPage(instant(beforeCreatedAt),beforeId));
    }
    @GetMapping("/mine") ResponseEntity<List<Map<String,Object>>> mine(@RequestParam(required=false) String beforeCreatedAt,
            @RequestParam(required=false) String beforeId,HttpServletRequest request){
        return paged(videos.minePage(user(request),instant(beforeCreatedAt),beforeId));
    }
    private static java.time.Instant instant(String value) {
        if(value==null||value.isBlank())return null;
        try {return java.time.Instant.parse(value);}
        catch(java.time.format.DateTimeParseException error) {throw ApiError.bad("beforeCreatedAt must be an ISO-8601 instant");}
    }
    private static ResponseEntity<List<Map<String,Object>>> paged(PublicVideoService.Page page) {
        var response=ResponseEntity.ok().header("X-Has-More",String.valueOf(page.hasMore()));
        if(page.hasMore()) {
            response.header("X-Next-Before-Created-At",page.nextBeforeCreatedAt().toString()).header("X-Next-Before-Id",page.nextBeforeId());
        }
        return response.body(page.items());
    }
    @PostMapping(consumes=MediaType.MULTIPART_FORM_DATA_VALUE) @ResponseStatus(HttpStatus.CREATED)
    Map<String,Object> upload(@RequestPart("file") MultipartFile file,@RequestParam String title,
            @RequestParam boolean rightsConfirmed,HttpServletRequest request) throws Exception {
        return videos.upload(user(request),title,rightsConfirmed,file);
    }
    @PostMapping(value="/{id}/revisions",consumes=MediaType.MULTIPART_FORM_DATA_VALUE) @ResponseStatus(HttpStatus.CREATED)
    Map<String,Object> replace(@PathVariable String id,@RequestPart("file") MultipartFile file,@RequestParam String title,
            @RequestParam boolean rightsConfirmed,@RequestParam long expectedVersion,HttpServletRequest request) throws Exception {
        return videos.replace(id,user(request),expectedVersion,title,rightsConfirmed,file);
    }
    @GetMapping("/{id}") Map<String,Object> get(@PathVariable String id){return videos.publishedDetail(id);}
    @PostMapping("/{id}/publish") Map<String,Object> publish(@PathVariable String id,@RequestBody Version input,HttpServletRequest request){
        videos.publish(id,user(request),input.sourceVersion());return videos.viewFor(videos.owned(id,user(request)));
    }
    @PostMapping("/{id}/withdraw") Map<String,Object> withdraw(@PathVariable String id,@RequestBody Version input,HttpServletRequest request){
        videos.withdraw(id,user(request),input.sourceVersion());return videos.viewFor(videos.owned(id,user(request)));
    }
    @PostMapping("/{id}/segments") @ResponseStatus(HttpStatus.CREATED)
    Map<String,Object> addSegment(@PathVariable String id,@RequestBody SegmentInput input,HttpServletRequest request){
        if(input.origin()!=null) {
            if(input.synthetic()||!"MANUAL".equals(input.origin()))throw ApiError.bad("invalid authored origin");
            return learning.addAuthoredSegment(id,user(request),input.sourceVersion(),input.startMs(),input.endMs(),
                    input.sourceType(),input.text(),input.origin());
        }
        return learning.addSegment(id,user(request),input.sourceVersion(),input.startMs(),input.endMs(),input.sourceType(),input.text(),input.synthetic());
    }
    @GetMapping("/{id}/segments") List<Map<String,Object>> segments(@PathVariable String id,@RequestParam long sourceVersion){
        return learning.segments(id,sourceVersion);
    }
    @GetMapping("/{id}/mine/segments") List<Map<String,Object>> ownSegments(@PathVariable String id,@RequestParam long sourceVersion,HttpServletRequest request){
        return learning.ownSegments(id,user(request),sourceVersion);
    }
    @GetMapping("/{id}/author-feedback") Map<String,Object> authorFeedback(@PathVariable String id,@RequestParam long sourceVersion,HttpServletRequest request){
        return learning.authorFeedback(id,user(request),sourceVersion);
    }
    @GetMapping(value="/{id}/author-feedback/export.html",produces=MediaType.TEXT_HTML_VALUE)
    ResponseEntity<String> authorFeedbackHtml(@PathVariable String id,@RequestParam long sourceVersion,HttpServletRequest request){
        String html=learning.authorFeedbackHtml(id,user(request),sourceVersion);
        return ResponseEntity.ok()
                .header(HttpHeaders.CACHE_CONTROL,"private, no-store")
                .header(HttpHeaders.CONTENT_DISPOSITION,"attachment; filename=\"feedback-"+id+"-v"+sourceVersion+".html\"")
                .contentType(new MediaType("text","html",java.nio.charset.StandardCharsets.UTF_8))
                .body(html);
    }
    @PostMapping("/{id}/danmu") @ResponseStatus(HttpStatus.CREATED)
    Map<String,Object> danmu(@PathVariable String id,@RequestBody DanmuInput input,HttpServletRequest request){
        return learning.sendDanmu(id,user(request),input.sourceVersion(),input.playbackMs(),input.text(),input.clientEventId(),input.color(),input.mode());
    }
    @PostMapping("/{id}/danmu/batch-ingest")
    @ResponseStatus(HttpStatus.CREATED)
    List<Map<String,Object>> batchIngest(@PathVariable String id, @RequestBody List<BatchDanmuInput> inputs,
            HttpServletRequest request) {
        if (microBatch == null) {
            throw ApiError.serviceUnavailable("danmu micro-batch is unavailable");
        }
        if (inputs == null || inputs.isEmpty() || inputs.size() > 500) {
            throw ApiError.bad("batch must contain 1..500 danmu events");
        }
        long sender = user(request);
        List<DanmuMicroBatchService.BatchEvent> events = new java.util.ArrayList<>(inputs.size());
        for (BatchDanmuInput input : inputs) {
            if (input == null) {
                throw ApiError.bad("batch event is required");
            }
            events.add(new DanmuMicroBatchService.BatchEvent(input.sourceVersion(), input.playbackMs(), input.text(),
                    input.clientEventId(), input.color(), input.mode()));
        }
        return microBatch.enqueueBatch(id, sender, events);
    }
    /**
     * Legacy first screen (first 500 rows, no cursor). Deprecated by PF-S3-02 in favour of
     * {@code /danmu/window}; kept unchanged so an older client still renders.
     */
    @SuppressWarnings("deprecation")
    @GetMapping("/{id}/danmu") ResponseEntity<List<Map<String,Object>>> danmu(@PathVariable String id,@RequestParam long sourceVersion){
        return ResponseEntity.ok().header("Deprecation","true")
                .header(HttpHeaders.LINK,"</api/v1/videos/"+id+"/danmu/window?sourceVersion="+sourceVersion+">; rel=\"successor-version\"")
                .body(learning.danmu(id,sourceVersion));
    }
    /** PF-S3-02: one page of the timeline after the (afterMs, afterId) cursor; limit 1..500, default 200. */
    @GetMapping("/{id}/danmu/window") Map<String,Object> danmuWindow(@PathVariable String id,@RequestParam long sourceVersion,
            @RequestParam(defaultValue="0") long afterMs,@RequestParam(defaultValue="0") long afterId,
            @RequestParam(defaultValue=""+VideoLearningService.WINDOW_DEFAULT) int limit){
        return learning.window(id,sourceVersion,afterMs,afterId,limit);
    }
    @GetMapping("/{id}/danmu/search") Map<String,Object> danmuSearch(@PathVariable String id,@RequestParam long sourceVersion,
            @RequestParam String q,@RequestParam(defaultValue="50") int limit){
        return learning.searchDanmu(id,sourceVersion,q,limit);
    }
    @DeleteMapping("/{id}/danmu/{danmuId}") Map<String,Object> deleteDanmu(@PathVariable String id,@PathVariable long danmuId,
            HttpServletRequest request){
        return learning.deleteDanmu(id,user(request),danmuId);
    }
    @PostMapping("/{id}/danmu/{danmuId}/report") @ResponseStatus(HttpStatus.CREATED)
    Map<String,Object> reportDanmu(@PathVariable String id,@PathVariable long danmuId,
            @RequestBody DanmuReportInput input,HttpServletRequest request){
        return learning.reportDanmu(id,user(request),danmuId,input==null?"":input.reason());
    }
    @PostMapping("/{id}/ask") Map<String,Object> ask(@PathVariable String id,@RequestBody Question input){
        return learning.ask(id,input.sourceVersion(),input.question());
    }
    @GetMapping("/{id}/captions") List<Map<String,Object>> captions(@PathVariable String id,
            @RequestParam(required=false) Long at_ms, @RequestParam(required=false) Long from_ms,
            @RequestParam(required=false) Long to_ms, @RequestParam(defaultValue="200") int limit) {
        return learning.captions(id, at_ms, from_ms, to_ms, limit);
    }
    @GetMapping("/{id}/captions/page") Map<String,Object> captionsPage(@PathVariable String id,
            @RequestParam(required=false) Long at_ms, @RequestParam(required=false) Long from_ms,
            @RequestParam(required=false) Long to_ms, @RequestParam(required=false) Long afterStartMs,
            @RequestParam(required=false) Long afterId, @RequestParam(defaultValue="200") int limit) {
        return learning.captionsPage(id, at_ms, from_ms, to_ms, afterStartMs, afterId, limit);
    }
    @PostMapping("/{id}/captions/import") @ResponseStatus(HttpStatus.CREATED)
    Map<String,Object> importCaptions(@PathVariable String id, @RequestBody CaptionImport input, HttpServletRequest request) {
        if (input == null) throw ApiError.bad("caption import body is required");
        return learning.importCaptions(id, user(request), input.sourceVersion(), input.origin(), input.lang(), input.format(), input.content());
    }
    @GetMapping(value="/{id}/captions.vtt", produces="text/vtt; charset=UTF-8")
    ResponseEntity<StreamingResponseBody> captionsVtt(@PathVariable String id) {
        StreamingResponseBody body = learning.captionsStream(id, true);
        return ResponseEntity.ok()
                .contentType(MediaType.parseMediaType("text/vtt;charset=UTF-8"))
                .header(HttpHeaders.CACHE_CONTROL, "private, no-store")
                .header("X-Content-Type-Options", "nosniff")
                .body(body);
    }
    @GetMapping(value="/{id}/captions.srt", produces="application/x-subrip; charset=UTF-8")
    ResponseEntity<StreamingResponseBody> captionsSrt(@PathVariable String id) {
        StreamingResponseBody body = learning.captionsStream(id, false);
        return ResponseEntity.ok()
                .contentType(MediaType.parseMediaType("application/x-subrip;charset=UTF-8"))
                .header(HttpHeaders.CACHE_CONTROL, "private, no-store")
                .header("X-Content-Type-Options", "nosniff")
                .body(body);
    }
    /**
     * PF-MEDIA-03: version-bound cover from the private bucket. Same controlled path as play;
     * no public bucket, no signed URL. A stale version (or a withdrawn video) is a plain 404.
     */
    @GetMapping("/{id}/cover") ResponseEntity<byte[]> cover(
            @PathVariable String id,
            @RequestParam long sourceVersion,
            @RequestHeader(value="If-None-Match",required=false) String ifNoneMatch){
        String key=videos.coverKey(id,sourceVersion);
        String etag="\"pf-cover-"+id+"-v"+sourceVersion+"\"";
        if(dev.pitayaflow.backend.visual.VideoVisualController.matchesIfNoneMatch(ifNoneMatch,etag)){
            if(metrics!=null){metrics.recordCoverEtag(true);}
            return ResponseEntity.status(HttpStatus.NOT_MODIFIED)
                    .eTag(etag)
                    .header(HttpHeaders.CACHE_CONTROL,"private, max-age=3600, must-revalidate")
                    .build();
        }
        if(metrics!=null){metrics.recordCoverEtag(false);}
        byte[] bytes=videos.coverBytes(key);
        return ResponseEntity.ok()
                .eTag(etag)
                .header(HttpHeaders.CACHE_CONTROL,"private, max-age=3600, must-revalidate")
                .header(HttpHeaders.CONTENT_DISPOSITION,"inline")
                .contentType(MediaType.IMAGE_JPEG).contentLength(bytes.length).body(bytes);
    }
    @GetMapping({"/{id}/play", "/{id}/playback"}) ResponseEntity<StreamingResponseBody> play(@PathVariable String id,
            @RequestParam(value="sourceVersion",required=false) Long expectedVersion,
            @RequestHeader(value="Range",required=false) String range,HttpServletRequest request) {
        Object attribute=request==null?null:request.getAttribute("pf_user_id");
        Long viewer=attribute instanceof Number number?number.longValue():null;
        boolean preview=request!=null && "true".equals(request.getParameter("preview"));
        if(preview&&(viewer==null||expectedVersion==null))throw ApiError.missing();
        var video=preview?videos.owned(id,viewer):videos.visible(id);
        if(preview&&!"DRAFT".equals(video.status()))throw ApiError.missing();
        // PF-S5-01: a versioned play link (issued by a learning card) must fail
        // closed if the public source was replaced/withdrawn between the card's
        // source check and this request. Unversioned play stays backwards
        // compatible with the existing S3 player.
        if(expectedVersion!=null && video.version()!=expectedVersion.longValue())throw ApiError.missing();
        long size=video.size();long start=0,end=size-1;
        boolean partial=range!=null;
        if(partial){
            var match=java.util.regex.Pattern.compile("^bytes=(\\d*)-(\\d*)$").matcher(range);
            if(!match.matches()||(match.group(1).isEmpty()&&match.group(2).isEmpty()))throw invalidRange();
            try {
                if(match.group(1).isEmpty()){
                    long suffix=Long.parseLong(match.group(2));if(suffix<=0)throw new NumberFormatException();start=Math.max(0,size-suffix);
                } else {start=Long.parseLong(match.group(1));if(!match.group(2).isEmpty())end=Math.min(size-1,Long.parseLong(match.group(2)));}
            } catch(NumberFormatException error){throw invalidRange();}
            if(start>=size||end<start)throw invalidRange();
        }
        long offset=start,length=end-start+1;
        // Only a body that actually streams counts as a play: HEAD/preflight never run this
        // lambda, so they cannot inflate the counter.
        StreamingResponseBody body=output->{
            var current=preview?videos.owned(id,viewer):videos.visible(id);
            if(preview&&!"DRAFT".equals(current.status()))throw new java.io.IOException("preview expired");
            if(current.version()!=video.version()||!current.objectKey().equals(video.objectKey()))throw new java.io.IOException("video source changed");
            if(expectedVersion!=null && current.version()!=expectedVersion.longValue())throw new java.io.IOException("video source version changed");
            try(var input=videos.openRange(current.objectKey(),offset,length)){input.transferTo(output);}
            if(!preview&&viewer!=null)videos.recordPlay(id,viewer);
        };
        var response=ResponseEntity.status(partial?HttpStatus.PARTIAL_CONTENT:HttpStatus.OK)
                .header(HttpHeaders.ACCEPT_RANGES,"bytes").header(HttpHeaders.CACHE_CONTROL,"private, no-store")
                .header(HttpHeaders.CONTENT_DISPOSITION,"inline").header("X-Content-Type-Options", "nosniff")
                .contentType(MediaType.parseMediaType(video.mediaKind().contentType()))
                .contentLength(length);
        if(partial)response.header(HttpHeaders.CONTENT_RANGE,"bytes "+start+"-"+end+"/"+size);
        if (request != null && "HEAD".equals(request.getMethod())) return response.build();
        if (playback != null && request != null) playback.bind(request, length);
        return response.body(body);
    }
    /** Test seam: same streaming contract without an HTTP request (play counting stays off). */
    ResponseEntity<StreamingResponseBody> play(String id,Long expectedVersion,String range){
        return play(id,expectedVersion,range,null);
    }
    private static ApiError invalidRange(){return new ApiError(HttpStatus.REQUESTED_RANGE_NOT_SATISFIABLE,"invalid range");}
}
