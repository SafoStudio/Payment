package com.safostudio.payment.merchant.api;

import com.safostudio.payment.merchant.service.MerchantCommands;
import com.safostudio.payment.payment.service.PaymentCommands;
import com.safostudio.payment.refund.domain.RefundRequestCommand;
import com.safostudio.payment.refund.service.RefundCommands;
import com.safostudio.payment.shared.exception.BusinessException;
import com.safostudio.payment.shared.exception.ErrorCode;
import com.safostudio.payment.shared.money.Money;
import com.safostudio.payment.shared.security.ExecutionContext;
import com.safostudio.payment.shared.security.ExecutionContexts;
import com.safostudio.payment.shared.security.Permissions;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.dao.DataAccessException;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.core.json.JsonFactory;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Versioned merchant API. Refund creation requests quota and retains independent finance approval.
 */
@RestController
@RequiredArgsConstructor
public class MerchantApi {
  private static final String INVALID_REQUEST = "INVALID_REQUEST";
  private static final String AMOUNT_FIELD = "amount";
  private static final String CURRENCY_FIELD = "currency";
  private static final String BINDING_ID_FIELD = "bindingId";
  private static final String ID_FIELD = "id";
  private static final String STATUS_FIELD = "status";
  private final PaymentCommands payments;
  private final RefundCommands refunds;
  private final MerchantCommands commands;
  private static final JsonMapper JSON =
      JsonMapper.builder(
              JsonFactory.builder().enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION).build())
          .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
          .build();

  @PostMapping("/api/v1/payments")
  @PreAuthorize("hasAuthority('" + Permissions.Organization.PAYMENT_CREATE + "')")
  public ResponseEntity<Map<String, String>> create(
      HttpServletRequest request, @AuthenticationPrincipal ExecutionContext context)
      throws IOException {
    var body =
        body(
            request,
            Set.of(AMOUNT_FIELD, CURRENCY_FIELD, "method", "merchantReference", BINDING_ID_FIELD));
    var money = Money.parse(text(body, AMOUNT_FIELD), text(body, CURRENCY_FIELD)).positive();
    var binding = body.has(BINDING_ID_FIELD) ? UUID.fromString(text(body, BINDING_ID_FIELD)) : null;
    UUID id =
        ExecutionContexts.call(
            context,
            () ->
                commands.create(
                    money,
                    text(body, "method"),
                    text(body, "merchantReference"),
                    idempotency(request),
                    binding));
    return ResponseEntity.accepted()
        .header("Location", "/api/v1/payments/" + id)
        .body(Map.of(ID_FIELD, id.toString(), STATUS_FIELD, "ACCEPTED"));
  }

  @PostMapping("/api/v1/payments/{id}/refunds")
  @PreAuthorize("hasAuthority('" + Permissions.Organization.REFUND_REQUEST + "')")
  public ResponseEntity<Map<String, String>> requestRefund(
      @PathVariable UUID id,
      HttpServletRequest request,
      @AuthenticationPrincipal ExecutionContext context)
      throws IOException {
    var body = body(request, Set.of(AMOUNT_FIELD, CURRENCY_FIELD, "reason"));
    var command =
        new RefundRequestCommand(
            id,
            Money.parse(text(body, AMOUNT_FIELD), text(body, CURRENCY_FIELD)).positive(),
            idempotency(request),
            text(body, "reason"));
    UUID refund =
        ExecutionContexts.call(
            context,
            () -> {
              payments.status(id).orElseThrow(MissingResource::new);
              return refunds.request(command);
            });
    return ResponseEntity.accepted()
        .header("Location", "/api/v1/payments/" + id + "/refunds")
        .body(
            Map.of(
                ID_FIELD, refund.toString(), "paymentId", id.toString(), STATUS_FIELD, "ACCEPTED"));
  }

  private static JsonNode body(HttpServletRequest request, Set<String> allowed) throws IOException {
    var contentType = request.getContentType();
    if (contentType == null
        || !contentType.split(";", 2)[0].strip().equalsIgnoreCase("application/json"))
      throw new IllegalArgumentException("JSON required");
    if (request.getContentLengthLong() > 8192) throw new BodyTooLarge();
    var bytes = request.getInputStream().readNBytes(8193);
    if (bytes.length > 8192) throw new BodyTooLarge();
    try {
      var body = JSON.readTree(bytes);
      if (body == null
          || !body.isObject()
          || body.properties().stream().anyMatch(p -> !allowed.contains(p.getKey())))
        throw new IllegalArgumentException("Invalid JSON fields");
      return body;
    } catch (RuntimeException invalid) {
      throw new IllegalArgumentException("Invalid JSON body");
    }
  }

  @PostMapping("/api/v1/payments/{id}/refunds/{refundId}/cancel")
  @PreAuthorize("hasAuthority('" + Permissions.Organization.REFUND_REQUEST + "')")
  public Map<String, String> cancelRefund(
      @PathVariable UUID id,
      @PathVariable UUID refundId,
      HttpServletRequest request,
      @AuthenticationPrincipal ExecutionContext context)
      throws IOException {
    if (request.getContentLengthLong() > 8192) throw new BodyTooLarge();
    if (request.getInputStream().read() != -1)
      throw new IllegalArgumentException("Cancellation has no request body");
    return ExecutionContexts.call(
        context,
        () -> {
          refunds
              .find(refundId)
              .filter(refund -> refund.paymentId().equals(id))
              .orElseThrow(MissingResource::new);
          refunds.cancelRequest(refundId);
          return Map.of(
              ID_FIELD, refundId.toString(), "paymentId", id.toString(), STATUS_FIELD, "CANCELLED");
        });
  }

  private static String text(JsonNode body, String name) {
    var value = body.get(name);
    if (value == null || !value.isString())
      throw new IllegalArgumentException("String field required");
    return value.asString();
  }

  private static String idempotency(HttpServletRequest request) {
    var values = Collections.list(request.getHeaders("Idempotency-Key"));
    if (values.size() != 1 || !values.getFirst().matches("[A-Za-z0-9._:-]{1,200}"))
      throw new IllegalArgumentException("Idempotency-Key required");
    return values.getFirst();
  }

  public record PaymentView(
      UUID id,
      String status,
      String accountingStatus,
      boolean reviewRequired,
      boolean fundingConfirmed,
      String customerActionUrl) {}

  public record RefundView(
      UUID id,
      String amount,
      String currency,
      String status,
      String accountingStatus,
      boolean reviewRequired) {}

  @GetMapping("/api/v1/payments/{id}")
  @PreAuthorize("hasAuthority('" + Permissions.Organization.PAYMENT_READ + "')")
  public PaymentView payment(
      @PathVariable UUID id, @AuthenticationPrincipal ExecutionContext context) {
    return ExecutionContexts.call(
        context,
        () -> {
          var value = payments.status(id).orElseThrow(MissingResource::new);
          return new PaymentView(
              value.paymentId(),
              value.state(),
              value.accountingStatus(),
              value.reviewRequired(),
              value.fundingConfirmed(),
              value.customerActionUrl());
        });
  }

  @GetMapping("/api/v1/payments/{id}/refunds")
  @PreAuthorize("hasAuthority('" + Permissions.Organization.REFUND_READ + "')")
  public ResponseEntity<List<RefundView>> refunds(
      @PathVariable UUID id,
      @RequestParam(required = false) String after,
      @RequestParam(defaultValue = "50") int limit,
      @AuthenticationPrincipal ExecutionContext context) {
    return ExecutionContexts.call(
        context,
        () -> {
          payments.status(id).orElseThrow(MissingResource::new);
          var page = refunds.forPayment(id, after, limit);
          var response = ResponseEntity.ok();
          if (page.nextCursor() != null) response.header("X-Next-Cursor", page.nextCursor());
          return response.body(
              page.items().stream()
                  .map(
                      r ->
                          new RefundView(
                              r.id(),
                              r.amount().toPlainString(),
                              r.currency(),
                              r.status(),
                              r.accountingStatus(),
                              r.reviewRequired()))
                  .toList());
        });
  }

  @ExceptionHandler(MissingResource.class)
  void missing(HttpServletResponse response) throws IOException {
    ApiKeyFilter.error(response, 404, "NOT_FOUND");
  }

  @ExceptionHandler(AccessDeniedException.class)
  void forbidden(HttpServletResponse response) throws IOException {
    ApiKeyFilter.error(response, 403, "FORBIDDEN");
  }

  @ExceptionHandler({
    IllegalArgumentException.class,
    org.springframework.web.method.annotation.MethodArgumentTypeMismatchException.class
  })
  void invalid(HttpServletResponse response) throws IOException {
    ApiKeyFilter.error(response, 400, INVALID_REQUEST);
  }

  @ExceptionHandler({
    DataAccessException.class,
    org.springframework.transaction.TransactionException.class
  })
  void unavailable(RuntimeException failure, HttpServletResponse response) throws IOException {
    String state = null;
    for (Throwable cause = failure; cause != null; cause = cause.getCause())
      if (cause instanceof java.sql.SQLException sql) state = sql.getSQLState();
    switch (state == null ? "" : state) {
      case "23505" -> ApiKeyFilter.error(response, 409, "IDEMPOTENCY_CONFLICT");
      case "22023" -> ApiKeyFilter.error(response, 400, INVALID_REQUEST);
      case "23514" -> ApiKeyFilter.error(response, 409, "OPERATION_NOT_ALLOWED");
      case "42501" -> ApiKeyFilter.error(response, 403, "FORBIDDEN");
      default -> ApiKeyFilter.error(response, 503, "TEMPORARILY_UNAVAILABLE");
    }
  }

  @ExceptionHandler(BusinessException.class)
  void business(BusinessException failure, HttpServletResponse response) throws IOException {
    ApiKeyFilter.error(
        response,
        failure.getCode() == ErrorCode.CONFLICT ? 409 : 400,
        failure.getCode() == ErrorCode.CONFLICT ? "IDEMPOTENCY_CONFLICT" : INVALID_REQUEST);
  }

  @ExceptionHandler(BodyTooLarge.class)
  void tooLarge(HttpServletResponse response) throws IOException {
    ApiKeyFilter.error(response, 413, "PAYLOAD_TOO_LARGE");
  }

  @ExceptionHandler(IOException.class)
  void unreadable(HttpServletResponse response) throws IOException {
    ApiKeyFilter.error(response, 400, INVALID_REQUEST);
  }

  static final class BodyTooLarge extends RuntimeException {}

  static final class MissingResource extends RuntimeException {}
}
