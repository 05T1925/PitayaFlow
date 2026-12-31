package dev.pitayaflow.backend;

import jakarta.servlet.http.HttpServletResponse;
import java.util.LinkedHashMap;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.TypeMismatchException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.ErrorResponse;
import org.springframework.web.HttpMediaTypeNotSupportedException;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.ServletRequestBindingException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.multipart.MaxUploadSizeExceededException;
import org.springframework.web.multipart.support.MissingServletRequestPartException;
import org.springframework.web.context.request.async.AsyncRequestNotUsableException;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.resource.NoResourceFoundException;
import org.springframework.web.util.DisconnectedClientHelper;

/**
 * PF-LV-M1 B2 (C4): one error body for every endpoint, {@code {status, code, message}}.
 *
 * <ul>
 *   <li>{@code status} is the HTTP status;</li>
 *   <li>{@code code} is the reason when it is a registered code, the code a registered legacy sentence
 *       maps to, or {@code HTTP_<status>} (logged without the reason text);</li>
 *   <li>{@code message} is always the Chinese text from {@code error-codes.json}; the English reason,
 *       stack and request are never echoed.</li>
 * </ul>
 *
 * <p>Controller-local {@code @ExceptionHandler}s (narration, video questions) run before this advice and
 * keep their bodies; the transcript and internal-agent controllers answer their classified refusals
 * themselves and rethrow the rest, which then lands here. New endpoints add no local handler (B5).
 * The upload limit (formerly {@code UploadLimitAdvice}) is handled here as {@code MEDIA_TOO_LARGE}.
 */
@RestControllerAdvice
final class ErrorEnvelopeAdvice {
    private static final Logger log=LoggerFactory.getLogger(ErrorEnvelopeAdvice.class);
    private final ErrorCodes codes;
    ErrorEnvelopeAdvice(ErrorCodes codes){this.codes=codes;}

    /** The three envelope fields, in this order, and nothing else. */
    static Map<String,Object> body(int status,ErrorCodes.Resolved resolved) {
        var body=new LinkedHashMap<String,Object>();
        body.put("status",status);body.put("code",resolved.code());body.put("message",resolved.message());
        return body;
    }

    @ExceptionHandler(PlaybackStreams.Busy.class)
    ResponseEntity<Map<String,Object>> playbackBusy(PlaybackStreams.Busy error, HttpServletResponse response) {
        clearPlaybackHeaders(response);
        var headers = new HttpHeaders();
        headers.setCacheControl("private, no-store");
        headers.set(HttpHeaders.RETRY_AFTER, "1");
        headers.set("X-Content-Type-Options", "nosniff");
        return envelope(503, "SERVICE_UNAVAILABLE", headers, error);
    }

    private static void clearPlaybackHeaders(HttpServletResponse response) {
        if (!"bytes".equalsIgnoreCase(response.getHeader(HttpHeaders.ACCEPT_RANGES))
                && !response.containsHeader(HttpHeaders.CONTENT_RANGE)) return;
        // MVC may have copied the 206 headers before scheduling the body. Keep CORS, cookies and
        // security headers, but never describe the JSON refusal as a byte range of the media.
        var retained = new HttpHeaders();
        for (String name : response.getHeaderNames()) {
            if (!HttpHeaders.CONTENT_LENGTH.equalsIgnoreCase(name)
                    && !HttpHeaders.CONTENT_TYPE.equalsIgnoreCase(name)
                    && !HttpHeaders.CONTENT_RANGE.equalsIgnoreCase(name)
                    && !HttpHeaders.CONTENT_DISPOSITION.equalsIgnoreCase(name)
                    && !HttpHeaders.ACCEPT_RANGES.equalsIgnoreCase(name)) {
                response.getHeaders(name).forEach(value -> retained.add(name, value));
            }
        }
        response.reset();
        retained.forEach((name, values) -> values.forEach(value -> response.addHeader(name, value)));
    }

    @ExceptionHandler(ResponseStatusException.class)
    @org.springframework.lang.Nullable
    ResponseEntity<Map<String,Object>> refused(ResponseStatusException error, HttpServletResponse response) {
        if (response.isCommitted()) return null;
        clearPlaybackHeaders(response);
        return envelope(error.getStatusCode().value(),error.getReason(),error.getHeaders(),error);
    }

    @ExceptionHandler(CaptionImportRejected.class)
    ResponseEntity<Map<String,Object>> captionImportRefused(CaptionImportRejected error) {
        Map<String,Object> result = body(400, codes.resolve(400, error.getReason()));
        result.put("imported", 0); result.put("replaced", 0); result.put("split", 0);
        result.put("rejected", error.rejected());
        return ResponseEntity.badRequest().contentType(MediaType.APPLICATION_JSON).body(result);
    }

    @ExceptionHandler(MaxUploadSizeExceededException.class)
    ResponseEntity<Map<String,Object>> tooLarge(MaxUploadSizeExceededException error) {
        return envelope(HttpStatus.PAYLOAD_TOO_LARGE.value(),"MEDIA_TOO_LARGE",HttpHeaders.EMPTY,error);
    }

    /** Spring's own request refusals (wrong method or content type, missing part, unknown path): no reason, so HTTP_<status>. */
    @ExceptionHandler({HttpRequestMethodNotSupportedException.class,HttpMediaTypeNotSupportedException.class,
            MissingServletRequestParameterException.class,MissingServletRequestPartException.class,
            ServletRequestBindingException.class,NoResourceFoundException.class})
    ResponseEntity<Map<String,Object>> framework(Exception error) {
        if(error instanceof ErrorResponse response)return envelope(response.getStatusCode().value(),null,response.getHeaders(),error);
        return envelope(HttpStatus.BAD_REQUEST.value(),null,HttpHeaders.EMPTY,error);
    }

    @ExceptionHandler({HttpMessageNotReadableException.class,TypeMismatchException.class})
    ResponseEntity<Map<String,Object>> unreadable(Exception error) {
        return envelope(HttpStatus.BAD_REQUEST.value(),null,HttpHeaders.EMPTY,error);
    }

    @ExceptionHandler(Exception.class)
    @org.springframework.lang.Nullable
    ResponseEntity<Map<String,Object>> internal(Exception error, HttpServletResponse response) {
        // A seek closes the previous range stream. Never append an error body to media or SSE.
        if (error instanceof AsyncRequestNotUsableException
                || (response.isCommitted() && DisconnectedClientHelper.isClientDisconnectedException(error))) {
            log.debug("response_stream_disconnected type={}", error.getClass().getSimpleName());
            return null;
        }
        // On an established SSE connection the container may report a peer reset as a
        // plain, localized IOException. Keep a transport signal without logging its text.
        if (response.isCommitted() && error instanceof java.io.IOException
                && response.getContentType() != null
                && MediaType.TEXT_EVENT_STREAM_VALUE.equalsIgnoreCase(response.getContentType().split(";", 2)[0].trim())) {
            log.warn("sse_stream_io_failure type={}", error.getClass().getSimpleName());
            return null;
        }
        String topFrame = java.util.Arrays.stream(error.getStackTrace())
                .filter(f -> f.getClassName().startsWith("dev.pitayaflow."))
                .findFirst()
                .map(StackTraceElement::toString)
                .orElseGet(() -> error.getStackTrace().length > 0 ? error.getStackTrace()[0].toString() : "unknown");
        log.error("unhandled_request_exception type={} at={} summary={}",
                error.getClass().getSimpleName(), topFrame, LogRedactor.redact(error.getMessage(), 160));
        if (response.isCommitted()) return null;
        clearPlaybackHeaders(response);
        return envelope(HttpStatus.INTERNAL_SERVER_ERROR.value(), "INTERNAL_ERROR", HttpHeaders.EMPTY, error);
    }

    private ResponseEntity<Map<String,Object>> envelope(int status,String reason,HttpHeaders headers,Exception error) {
        ErrorCodes.Resolved resolved=codes.resolve(status,reason);
        if(!resolved.registered()) {
            log.warn("error_code_unregistered status={} exception_type={} code={}",status,error.getClass().getSimpleName(),resolved.code());
        }
        // The body is JSON even when the request asked for an event stream, so the refusal is still readable.
        return ResponseEntity.status(status).headers(headers).contentType(MediaType.APPLICATION_JSON).body(body(status,resolved));
    }
}
