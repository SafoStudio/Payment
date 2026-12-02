package com.safostudio.payment.user.auth.api;

import com.safostudio.payment.shared.exception.BusinessException;
import java.util.Map;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

@RestControllerAdvice(basePackageClasses = RegistrationController.class)
public class IdentityExceptionHandler {
  @ExceptionHandler(BusinessException.class)
  public ResponseEntity<?> business(BusinessException error) {
    return ResponseEntity.badRequest()
        .body(Map.of("error", error.getMessage(), "code", error.getCode().name()));
  }

  @ExceptionHandler(MethodArgumentNotValidException.class)
  public ResponseEntity<?> validation(MethodArgumentNotValidException error) {
    return ResponseEntity.badRequest().body(Map.of("error", "Invalid request fields"));
  }

  @ExceptionHandler(DataIntegrityViolationException.class)
  public ResponseEntity<?> conflict(DataIntegrityViolationException error) {
    return ResponseEntity.status(409)
        .body(Map.of("error", "Identity conflicts with an existing account"));
  }

  @ExceptionHandler(AccessDeniedException.class)
  public ResponseEntity<?> denied(AccessDeniedException error) {
    return ResponseEntity.status(403).body(Map.of("error", "Access denied"));
  }
}
