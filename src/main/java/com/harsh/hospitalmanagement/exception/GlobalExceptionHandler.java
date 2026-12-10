package com.harsh.hospitalmanagement.exception;

import com.harsh.hospitalmanagement.config.SensitiveResponseHeaders;
import org.hibernate.exception.ConstraintViolationException;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.security.core.AuthenticationException;
import org.springframework.web.HttpMediaTypeNotSupportedException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.multipart.MaxUploadSizeExceededException;
import org.springframework.web.multipart.MultipartException;

import java.sql.SQLException;
import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

@RestControllerAdvice
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
public class GlobalExceptionHandler {

    private static final String CONFIRMED_SLOT_UNIQUE_INDEX = "uq_appointments_confirmed_slot";

    @ExceptionHandler(ResourceNotFoundException.class)
    public ResponseEntity<Map<String, Object>> handleResourceNotFound(
            ResourceNotFoundException ex) {

        Map<String, Object> response = new HashMap<>();

        response.put("timestamp", LocalDateTime.now());
        response.put("status", HttpStatus.NOT_FOUND.value());
        response.put("message", ex.getMessage());

        return SensitiveResponseHeaders.apply(ResponseEntity.status(HttpStatus.NOT_FOUND))
                .body(response);
    }

    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ResponseEntity<Map<String, Object>> handleValidationErrors(
            MethodArgumentNotValidException ex) {

        Map<String, String> errors = new HashMap<>();

        ex.getBindingResult()
                .getFieldErrors()
                .forEach(error ->
                        errors.put(
                                error.getField(),
                                error.getDefaultMessage()
                        )
                );

        Map<String, Object> response = new HashMap<>();

        response.put("timestamp", LocalDateTime.now());
        response.put("status", HttpStatus.BAD_REQUEST.value());
        response.put("message", "Validation failed");
        response.put("errors", errors);

        return SensitiveResponseHeaders.apply(ResponseEntity.status(HttpStatus.BAD_REQUEST))
                .body(response);
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    public ResponseEntity<Map<String, Object>> handleUnreadableBody(
            HttpMessageNotReadableException ex) {

        Map<String, Object> response = new HashMap<>();

        response.put("timestamp", LocalDateTime.now());
        response.put("status", HttpStatus.BAD_REQUEST.value());
        response.put("message", "Invalid request body");

        return SensitiveResponseHeaders.apply(ResponseEntity.status(HttpStatus.BAD_REQUEST))
                .body(response);
    }

    @ExceptionHandler(BadRequestException.class)
    public ResponseEntity<Map<String, Object>> handleBadRequest(
            BadRequestException ex) {

        Map<String, Object> response = new HashMap<>();

        response.put("timestamp", LocalDateTime.now());
        response.put("status", HttpStatus.BAD_REQUEST.value());
        response.put("message", ex.getMessage());

        return SensitiveResponseHeaders.apply(ResponseEntity.status(HttpStatus.BAD_REQUEST))
                .body(response);
    }

    @ExceptionHandler(MethodArgumentTypeMismatchException.class)
    public ResponseEntity<Map<String, Object>> handleMethodArgumentTypeMismatch(
            MethodArgumentTypeMismatchException ex) {

        Map<String, Object> response = new HashMap<>();

        response.put("timestamp", LocalDateTime.now());
        response.put("status", HttpStatus.BAD_REQUEST.value());
        response.put("message", "Invalid value for parameter '" + ex.getName() + "'");

        return SensitiveResponseHeaders.apply(ResponseEntity.status(HttpStatus.BAD_REQUEST))
                .body(response);
    }

    @ExceptionHandler(AuthenticationException.class)
    public ResponseEntity<Map<String, Object>> handleAuthenticationException(
            AuthenticationException ex) {

        Map<String, Object> response = new HashMap<>();

        response.put("timestamp", LocalDateTime.now());
        response.put("status", HttpStatus.UNAUTHORIZED.value());
        response.put("message", "Invalid email or password");

        return SensitiveResponseHeaders.apply(ResponseEntity.status(HttpStatus.UNAUTHORIZED))
                .body(response);
    }

    @ExceptionHandler(ForbiddenException.class)
    public ResponseEntity<Map<String, Object>> handleForbidden(
            ForbiddenException ex) {

        Map<String, Object> response = new HashMap<>();

        response.put("timestamp", LocalDateTime.now());
        response.put("status", HttpStatus.FORBIDDEN.value());
        response.put("message", ex.getMessage());

        return SensitiveResponseHeaders.apply(ResponseEntity.status(HttpStatus.FORBIDDEN))
                .body(response);
    }

    @ExceptionHandler(ConflictException.class)
    public ResponseEntity<Map<String, Object>> handleConflict(
            ConflictException ex) {

        Map<String, Object> response = new HashMap<>();

        response.put("timestamp", LocalDateTime.now());
        response.put("status", HttpStatus.CONFLICT.value());
        response.put("message", ex.getMessage());
        if (ex.getCode() != null) {
            response.put("code", ex.getCode());
        }

        return SensitiveResponseHeaders.apply(ResponseEntity.status(HttpStatus.CONFLICT))
                .body(response);
    }

    @ExceptionHandler(org.springframework.dao.DataIntegrityViolationException.class)
    public ResponseEntity<Map<String, Object>> handleDataIntegrityViolation(
            org.springframework.dao.DataIntegrityViolationException ex) {

        Map<String, Object> response = new HashMap<>();

        response.put("timestamp", LocalDateTime.now());
        response.put("status", HttpStatus.CONFLICT.value());
        if (isConfirmedSlotConflict(ex)) {
            response.put("code", "SLOT_ALREADY_BOOKED");
            response.put("message", "This appointment slot is already booked. Please choose another available slot.");
        } else {
            response.put("message", "Request conflicts with an existing record or database constraint");
        }

        return SensitiveResponseHeaders.apply(ResponseEntity.status(HttpStatus.CONFLICT))
                .body(response);
    }

    private static boolean isConfirmedSlotConflict(Throwable ex) {
        Throwable cursor = ex;
        for (int depth = 0; cursor != null && depth < 16; depth++) {
            if (cursor instanceof ConstraintViolationException cve) {
                String constraintName = cve.getConstraintName();
                if (constraintName != null
                        && constraintName.toLowerCase(Locale.ROOT).contains(CONFIRMED_SLOT_UNIQUE_INDEX)) {
                    return true;
                }
            }
            if (cursor instanceof SQLException sqlEx && "23505".equals(sqlEx.getSQLState())) {
                String msg = sqlEx.getMessage();
                if (msg != null && msg.toLowerCase(Locale.ROOT).contains(CONFIRMED_SLOT_UNIQUE_INDEX)) {
                    return true;
                }
            }
            cursor = cursor.getCause();
        }
        return false;
    }

    @ExceptionHandler(MaxUploadSizeExceededException.class)
    public ResponseEntity<Map<String, Object>> handleMaxUploadSizeExceeded(
            MaxUploadSizeExceededException ex) {

        Map<String, Object> response = new HashMap<>();

        response.put("timestamp", LocalDateTime.now());
        response.put("status", HttpStatus.PAYLOAD_TOO_LARGE.value());
        response.put("message", "Uploaded file exceeds the maximum allowed size of 5 MB");

        return SensitiveResponseHeaders.apply(ResponseEntity.status(HttpStatus.PAYLOAD_TOO_LARGE))
                .body(response);
    }

    @ExceptionHandler(MultipartException.class)
    public ResponseEntity<Map<String, Object>> handleMultipartException(
            MultipartException ex) {

        if (isSizeLimitExceeded(ex)) {
            return handleMaxUploadSizeExceeded(
                    ex instanceof MaxUploadSizeExceededException maxEx ? maxEx : null);
        }

        Map<String, Object> response = new HashMap<>();

        response.put("timestamp", LocalDateTime.now());
        response.put("status", HttpStatus.BAD_REQUEST.value());
        response.put("message", "Invalid multipart upload request");

        return SensitiveResponseHeaders.apply(ResponseEntity.status(HttpStatus.BAD_REQUEST))
                .body(response);
    }

    private static boolean isSizeLimitExceeded(Throwable ex) {
        Throwable cursor = ex;
        for (int depth = 0; cursor != null && depth < 16; depth++) {
            String name = cursor.getClass().getSimpleName();
            if (cursor instanceof MaxUploadSizeExceededException
                    || "SizeLimitExceededException".equals(name)
                    || "FileSizeLimitExceededException".equals(name)
                    || "SizeException".equals(name)) {
                return true;
            }
            cursor = cursor.getCause();
        }
        return false;
    }

    @ExceptionHandler(HttpMediaTypeNotSupportedException.class)
    public ResponseEntity<Map<String, Object>> handleMediaTypeNotSupported(
            HttpMediaTypeNotSupportedException ex) {

        Map<String, Object> response = new HashMap<>();

        response.put("timestamp", LocalDateTime.now());
        response.put("status", HttpStatus.UNSUPPORTED_MEDIA_TYPE.value());
        response.put("message", "Unsupported content type for this request");

        return SensitiveResponseHeaders.apply(ResponseEntity.status(HttpStatus.UNSUPPORTED_MEDIA_TYPE))
                .body(response);
    }

    @ExceptionHandler(DocumentStorageUnavailableException.class)
    public ResponseEntity<Map<String, Object>> handleDocumentStorageUnavailable(
            DocumentStorageUnavailableException ex) {

        Map<String, Object> response = new HashMap<>();

        response.put("timestamp", LocalDateTime.now());
        response.put("status", HttpStatus.SERVICE_UNAVAILABLE.value());
        response.put("message", "Document storage service is temporarily unavailable");

        return SensitiveResponseHeaders.apply(ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE))
                .body(response);
    }

    @ExceptionHandler(DocumentIntegrityException.class)
    public ResponseEntity<Map<String, Object>> handleDocumentIntegrity(
            DocumentIntegrityException ex) {

        Map<String, Object> response = new HashMap<>();

        response.put("timestamp", LocalDateTime.now());
        response.put("status", HttpStatus.INTERNAL_SERVER_ERROR.value());
        response.put("code", "DOCUMENT_INTEGRITY_ERROR");
        response.put("message", "Verification document could not be verified. Please contact an administrator.");

        return SensitiveResponseHeaders.apply(ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR))
                .body(response);
    }

    @ExceptionHandler(DocumentUploadException.class)
    public ResponseEntity<Map<String, Object>> handleDocumentUpload(
            DocumentUploadException ex) {

        Map<String, Object> response = new HashMap<>();

        response.put("timestamp", LocalDateTime.now());
        response.put("status", HttpStatus.INTERNAL_SERVER_ERROR.value());
        response.put("code", "DOCUMENT_UPLOAD_ERROR");
        response.put("message", "Verification upload could not be processed. Please try again.");

        return SensitiveResponseHeaders.apply(ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR))
                .body(response);
    }

}
