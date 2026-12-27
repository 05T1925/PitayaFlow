package dev.pitayaflow.backend;

import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

public final class ApiError extends ResponseStatusException {
    public ApiError(HttpStatus status, String reason) { super(status, reason); }
    public static ApiError bad(String reason) { return new ApiError(HttpStatus.BAD_REQUEST, reason); }
    public static ApiError conflict(String reason) { return new ApiError(HttpStatus.CONFLICT, reason); }
    public static ApiError missing() { return new ApiError(HttpStatus.NOT_FOUND, "resource not found"); }
    public static ApiError unauthorized() { return new ApiError(HttpStatus.UNAUTHORIZED, "login required"); }
    public static ApiError forbidden(String reason) { return new ApiError(HttpStatus.FORBIDDEN, reason); }
    public static ApiError tooManyRequests(String reason) { return new ApiError(HttpStatus.TOO_MANY_REQUESTS, reason); }
    public static ApiError serviceUnavailable(String reason) { return new ApiError(HttpStatus.SERVICE_UNAVAILABLE, reason); }
}
