package com.safostudio.payment.shared.exception;

import java.util.UUID;
import lombok.Getter;

@Getter
public class BusinessException extends RuntimeException {

  private final ErrorCode code;

  public BusinessException(ErrorCode code, String message) {
    super(message);
    this.code = code;
  }

  public BusinessException(ErrorCode code, String message, Throwable cause) {
    super(message, cause);
    this.code = code;
  }

  public static BusinessException invalidAmount() {
    return new BusinessException(ErrorCode.INVALID_AMOUNT, "Amount must be positive");
  }

  public static BusinessException invalidCurrency(String currency) {
    return new BusinessException(ErrorCode.INVALID_CURRENCY, "Invalid currency code: " + currency);
  }

  public static BusinessException userNotFound(UUID id) {
    return new BusinessException(ErrorCode.USER_NOT_FOUND, "User not found: " + id);
  }

  public static BusinessException userNotFoundByEmail(String email) {
    return new BusinessException(ErrorCode.USER_NOT_FOUND, "User not found by email: " + email);
  }

  public static BusinessException userAlreadyExists(String field, String value) {
    return new BusinessException(
        ErrorCode.USER_ALREADY_EXISTS, "User with %s %s already exists".formatted(field, value));
  }

  public static BusinessException validationError(String message) {
    return new BusinessException(ErrorCode.VALIDATION_ERROR, message);
  }

  public static BusinessException userDeleted(UUID id) {
    return new BusinessException(ErrorCode.USER_NOT_ACTIVE, "User %s is deleted".formatted(id));
  }
}
