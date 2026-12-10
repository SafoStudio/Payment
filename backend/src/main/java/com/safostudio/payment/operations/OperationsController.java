package com.safostudio.payment.operations;

import com.safostudio.payment.shared.security.ExecutionContext;
import com.safostudio.payment.shared.security.ExecutionTransactions;
import java.util.List;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.graphql.data.method.annotation.Argument;
import org.springframework.graphql.data.method.annotation.ContextValue;
import org.springframework.graphql.data.method.annotation.MutationMapping;
import org.springframework.graphql.data.method.annotation.QueryMapping;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.stereotype.Controller;
import tools.jackson.databind.ObjectMapper;

@Controller
@RequiredArgsConstructor
@PreAuthorize("isAuthenticated()")
public class OperationsController {
  private static final ObjectMapper JSON = new ObjectMapper();
  private final ExecutionTransactions transactions;
  private final JdbcTemplate jdbc;

  public record Observation(String at, String outcome, boolean accepted) {}

  public record Attempt(int number, String state, String adapter, List<Observation> observations) {}

  public record SupportGrant(UUID id, UUID supportUserId, String expiresAt) {}

  public record Timeline(
      UUID paymentId,
      String state,
      String accountingStatus,
      boolean reviewRequired,
      List<Attempt> attempts) {}

  @QueryMapping
  public Timeline operationalPaymentTimeline(
      @Argument UUID paymentId,
      @Argument UUID supportGrantId,
      @ContextValue ExecutionContext executionContext) {
    return transactions.write(
        executionContext,
        () -> {
          var result =
              jdbc.queryForObject(
                  "SELECT operational_payment_timeline(?,?)::text",
                  String.class,
                  paymentId,
                  supportGrantId);
          return result == null ? null : JSON.readValue(result, Timeline.class);
        });
  }

  @MutationMapping
  public UUID grantPaymentSupport(
      @Argument UUID paymentId,
      @Argument UUID supportUserId,
      @ContextValue ExecutionContext executionContext) {
    return transactions.write(
        executionContext,
        () ->
            jdbc.queryForObject(
                "SELECT grant_payment_support(?,?)", UUID.class, paymentId, supportUserId));
  }

  @QueryMapping
  public List<SupportGrant> paymentSupportGrants(
      @Argument UUID paymentId, @ContextValue ExecutionContext executionContext) {
    return transactions.read(
        executionContext,
        () ->
            jdbc.query(
                "SELECT * FROM list_payment_support(?)",
                (row, index) ->
                    new SupportGrant(
                        row.getObject("id", UUID.class),
                        row.getObject("support_user_id", UUID.class),
                        row.getTimestamp("expires_at").toInstant().toString()),
                paymentId));
  }

  @QueryMapping
  public boolean organizationSalesHold(
      @Argument UUID organizationId, @ContextValue ExecutionContext executionContext) {
    return Boolean.TRUE.equals(
        transactions.read(
            executionContext,
            () ->
                jdbc.queryForObject(
                    "SELECT get_organization_sales_hold(?)", Boolean.class, organizationId)));
  }

  @MutationMapping
  public boolean revokePaymentSupport(
      @Argument UUID grantId, @ContextValue ExecutionContext executionContext) {
    return Boolean.TRUE.equals(
        transactions.write(
            executionContext,
            () -> jdbc.queryForObject("SELECT revoke_payment_support(?)", Boolean.class, grantId)));
  }

  @MutationMapping
  public boolean setOrganizationSalesHold(
      @Argument UUID organizationId,
      @Argument boolean held,
      @ContextValue ExecutionContext executionContext) {
    return Boolean.TRUE.equals(
        transactions.write(
            executionContext,
            () ->
                jdbc.queryForObject(
                    "SELECT set_organization_sales_hold(?,?)",
                    Boolean.class,
                    organizationId,
                    held)));
  }
}
