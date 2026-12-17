package com.gatar.recipedealer.web;

import java.util.LinkedHashMap;
import java.util.Map;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.multipart.MaxUploadSizeExceededException;
import org.springframework.web.multipart.MultipartException;

import com.gatar.recipedealer.capture.InvalidCaptureException;
import com.gatar.recipedealer.lock.LockService;

@RestControllerAdvice
public class ApiExceptionHandler {

    @ExceptionHandler(MethodArgumentNotValidException.class)
    ResponseEntity<ApiError> invalidArgument(MethodArgumentNotValidException e) {
        var details = e.getBindingResult().getFieldErrors().stream()
                .map(error -> error.getField() + ": " + error.getDefaultMessage())
                .toList();
        return ResponseEntity.badRequest().body(new ApiError("invalid_request", details));
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    ResponseEntity<ApiError> unreadable(HttpMessageNotReadableException e) {
        return ResponseEntity.badRequest().body(ApiError.of("invalid_request", "malformed JSON body"));
    }

    /** A path or query value of the wrong type, e.g. {@code GET /v1/recipes/not-a-uuid}. */
    @ExceptionHandler(MethodArgumentTypeMismatchException.class)
    ResponseEntity<ApiError> typeMismatch(MethodArgumentTypeMismatchException e) {
        Class<?> type = e.getRequiredType();
        return ResponseEntity.badRequest().body(ApiError.of("invalid_request",
                e.getName() + ": not a valid " + (type == null ? "value" : type.getSimpleName())));
    }

    @ExceptionHandler(MissingServletRequestParameterException.class)
    ResponseEntity<ApiError> missingParameter(MissingServletRequestParameterException e) {
        return ResponseEntity.badRequest().body(ApiError.of("invalid_request", e.getParameterName() + ": required"));
    }

    @ExceptionHandler(InvalidCaptureException.class)
    ResponseEntity<ApiError> invalidCapture(InvalidCaptureException e) {
        return ResponseEntity.badRequest().body(new ApiError(e.error(), e.details()));
    }

    @ExceptionHandler(MaxUploadSizeExceededException.class)
    ResponseEntity<ApiError> tooLarge(MaxUploadSizeExceededException e) {
        return ResponseEntity.status(HttpStatus.CONTENT_TOO_LARGE)
                .body(ApiError.of("payload_too_large", "max 25 MB per file and 50 MB per request"));
    }

    @ExceptionHandler(MultipartException.class)
    ResponseEntity<ApiError> badMultipart(MultipartException e) {
        return ResponseEntity.badRequest().body(ApiError.of("invalid_request", "malformed multipart request"));
    }

    /** 409 with who holds the edit lock and until when. */
    @ExceptionHandler(LockService.LockedException.class)
    ResponseEntity<Map<String, Object>> locked(LockService.LockedException e) {
        return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of("error", "locked",
                "lockedBy", e.holder().lockedBy(), "expiresAt", e.holder().expiresAt()));
    }

    /** {@link ApiError}, plus the exception's additional fields when it has some. */
    @ExceptionHandler(ApiException.class)
    ResponseEntity<Object> api(ApiException e) {
        ApiError error = ApiError.of(e.error(), e.getMessage());
        if (e.extra().isEmpty()) {
            return ResponseEntity.status(e.status()).body(error);
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("error", error.error());
        body.put("details", error.details());
        body.putAll(e.extra());
        return ResponseEntity.status(e.status()).body(body);
    }

    @ExceptionHandler(NotFoundException.class)
    ResponseEntity<ApiError> notFound(NotFoundException e) {
        return ResponseEntity.status(HttpStatus.NOT_FOUND).body(ApiError.of("not_found", e.getMessage()));
    }
}
