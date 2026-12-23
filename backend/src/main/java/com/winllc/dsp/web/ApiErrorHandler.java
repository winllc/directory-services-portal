package com.winllc.dsp.web;

import com.winllc.dsp.audit.AccessDenials;
import com.winllc.dsp.audit.AuditUnavailableException;
import com.winllc.dsp.config.ApiPaths;
import com.winllc.dsp.ldap.DirectoryException;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.core.Authentication;
import com.winllc.dsp.util.LogSafe;
import com.winllc.dsp.model.SessionUser;
import com.winllc.dsp.license.LicenseRequiredException;
import com.winllc.dsp.x509.CertificateRejectedException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.ConstraintViolationException;
import java.util.LinkedHashMap;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.TypeMismatchException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.ErrorResponse;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.HandlerMethodValidationException;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.servlet.resource.NoResourceFoundException;

/** Renders every API error as {"error": message, "details": {field: message}}. */
@RestControllerAdvice
public class ApiErrorHandler {
  private static final Logger log = LoggerFactory.getLogger(ApiErrorHandler.class);

  private final AccessDenials denials;

  public ApiErrorHandler(AccessDenials denials) {
    this.denials = denials;
  }

  private static ResponseEntity<Map<String, Object>> body(HttpStatus status, String message, Map<String, ?> details) {
    Map<String, Object> b = new LinkedHashMap<>();
    b.put("error", message);
    if (details != null && !details.isEmpty()) b.put("details", details);
    return ResponseEntity.status(status).body(b);
  }

  @ExceptionHandler(ApiException.class)
  ResponseEntity<Map<String, Object>> api(ApiException e, HttpServletRequest request) {
    if (e.status() == HttpStatus.FORBIDDEN) denials.denied(request, e.code() != null ? e.code() : "forbidden", e.getMessage());
    ResponseEntity<Map<String, Object>> r = body(e.status(), e.getMessage(), e.details());
    if (e.code() != null) r.getBody().put("code", e.code());
    return r;
  }

  /** A security action that could not be audited was not performed. */
  @ExceptionHandler(AuditUnavailableException.class)
  ResponseEntity<Map<String, Object>> auditUnavailable(AuditUnavailableException e) {
    log.error("Refused an action that could not be audited: {}", e.getMessage());
    return body(HttpStatus.SERVICE_UNAVAILABLE, "The audit log can't be written, so this action was not performed. "
        + "Ask an administrator to check the portal's audit directory.", null);
  }

  @ExceptionHandler(CertificateRejectedException.class)
  ResponseEntity<Map<String, Object>> certificate(CertificateRejectedException e) {
    return body(HttpStatus.UNAUTHORIZED, e.getMessage(), null);
  }

  @ExceptionHandler(DirectoryException.class)
  ResponseEntity<Map<String, Object>> directory(DirectoryException e, HttpServletRequest request) {
    if (e.status() == HttpStatus.FORBIDDEN) denials.denied(request, "directory_insufficient_access", e.getMessage());
    String message = e.getMessage();
    if (!signedIn()) {
      // No one is signed in (sign-in by password, certificate or single sign-on): what the
      // directory said can name its host and port, the LDAP library and the state of an account
      // (P2-SEC-04). It goes to the log; whoever asked gets a fixed sentence and the same status.
      log.warn("Directory error on a request without a signed-in user ({}): {}", e.code(), LogSafe.of(e.getMessage()));
      message = e.code() == DirectoryException.Code.UNAVAILABLE ? DIRECTORY_UNAVAILABLE : DIRECTORY_FAILED;
    }
    ResponseEntity<Map<String, Object>> r = body(e.status(), message, null);
    r.getBody().put("code", e.code().name());
    return r;
  }

  static final String DIRECTORY_UNAVAILABLE = "The directory is unavailable at the moment. Try again shortly.";
  static final String DIRECTORY_FAILED = "The directory could not process the request.";

  private static boolean signedIn() {
    Authentication auth = SecurityContextHolder.getContext().getAuthentication();
    return auth != null && auth.getPrincipal() instanceof SessionUser;
  }

  /** {"error": message, "code": "license_required" | "license_read_only" | "feature_not_licensed", "state", "feature"?}. */
  @ExceptionHandler(LicenseRequiredException.class)
  ResponseEntity<Map<String, Object>> license(LicenseRequiredException e, HttpServletRequest request) {
    denials.denied(request, e.code(), e.getMessage());
    ResponseEntity<Map<String, Object>> r = body(HttpStatus.FORBIDDEN, e.getMessage(), null);
    r.getBody().put("code", e.code());
    r.getBody().put("state", e.state());
    if (e.feature() != null) r.getBody().put("feature", e.feature().id());
    return r;
  }

  @ExceptionHandler(MethodArgumentNotValidException.class)
  ResponseEntity<Map<String, Object>> invalid(MethodArgumentNotValidException e) {
    Map<String, String> details = new LinkedHashMap<>();
    e.getBindingResult().getFieldErrors().forEach(f -> details.putIfAbsent(f.getField(), f.getDefaultMessage()));
    e.getBindingResult().getGlobalErrors().forEach(g -> details.putIfAbsent(g.getObjectName(), g.getDefaultMessage()));
    return body(HttpStatus.BAD_REQUEST, "Invalid request", details);
  }

  @ExceptionHandler(HandlerMethodValidationException.class)
  ResponseEntity<Map<String, Object>> invalidParams(HandlerMethodValidationException e) {
    Map<String, String> details = new LinkedHashMap<>();
    e.getParameterValidationResults().forEach(r -> r.getResolvableErrors()
        .forEach(err -> details.putIfAbsent(r.getMethodParameter().getParameterName(), err.getDefaultMessage())));
    return body(HttpStatus.BAD_REQUEST, "Invalid request", details);
  }

  @ExceptionHandler(ConstraintViolationException.class)
  ResponseEntity<Map<String, Object>> violations(ConstraintViolationException e) {
    Map<String, String> details = new LinkedHashMap<>();
    e.getConstraintViolations().forEach(v -> details.putIfAbsent(v.getPropertyPath().toString(), v.getMessage()));
    return body(HttpStatus.BAD_REQUEST, "Invalid request", details);
  }

  @ExceptionHandler(HttpMessageNotReadableException.class)
  ResponseEntity<Map<String, Object>> unreadable(HttpMessageNotReadableException e) {
    return body(HttpStatus.BAD_REQUEST, "Malformed request body", null);
  }

  @ExceptionHandler(MissingServletRequestParameterException.class)
  ResponseEntity<Map<String, Object>> missingParam(MissingServletRequestParameterException e) {
    return body(HttpStatus.BAD_REQUEST, "Query parameter \"" + e.getParameterName() + "\" is required", null);
  }

  @ExceptionHandler(NoResourceFoundException.class)
  ResponseEntity<Map<String, Object>> notFound(NoResourceFoundException e, HttpServletRequest request) {
    if (ApiPaths.api(request)) return body(HttpStatus.NOT_FOUND, "Unknown API endpoint", null);
    // This service only serves the API; the web client is deployed separately (web/ image or Vite dev server).
    return body(HttpStatus.NOT_FOUND, "This is the portal API (under /api). Open the web client instead: "
        + "http://localhost:5173 with npm run dev, or the web service in docker compose.", null);
  }

  @ExceptionHandler(HttpRequestMethodNotSupportedException.class)
  ResponseEntity<Map<String, Object>> method(HttpRequestMethodNotSupportedException e) {
    return body(HttpStatus.METHOD_NOT_ALLOWED, "Method not allowed", null);
  }

  /** A query or path value of the wrong type ({@code ?page=abc}): the client's mistake. */
  @ExceptionHandler(TypeMismatchException.class)
  ResponseEntity<Map<String, Object>> typeMismatch(TypeMismatchException e) {
    String name = e instanceof MethodArgumentTypeMismatchException m ? m.getName() : e.getPropertyName();
    return body(HttpStatus.BAD_REQUEST, name == null ? "Invalid request" : "Invalid value for \"" + name + "\"", null);
  }

  @ExceptionHandler(Exception.class)
  ResponseEntity<Map<String, Object>> unexpected(Exception e) {
    // The framework's own errors carry their status (415 for a content type it can't read, 406, a
    // missing header...): a client's mistake, answered as such and not logged as a failure (SEC-08).
    if (e instanceof ErrorResponse r) {
      HttpStatus status = HttpStatus.resolve(r.getStatusCode().value());
      if (status != null && status.is4xxClientError()) {
        log.debug("Refused a request: {}", e.toString());
        return body(status, status.getReasonPhrase(), null);
      }
    }
    log.error("Unhandled error", e);
    return body(HttpStatus.INTERNAL_SERVER_ERROR, "Internal server error", null);
  }
}
