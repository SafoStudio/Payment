package com.safostudio.payment.refund.repository;

import com.safostudio.payment.refund.domain.RefundCapacity;
import com.safostudio.payment.refund.domain.RefundRequestCommand;
import com.safostudio.payment.shared.money.Money;
import com.safostudio.payment.shared.security.DataScope;
import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Repository
@RequiredArgsConstructor
@Transactional(propagation = Propagation.MANDATORY)
public class RefundRepository {
  private final JdbcTemplate jdbc;

  public record Refund(
      UUID id,
      UUID paymentId,
      BigDecimal amount,
      String currency,
      String status,
      String accountingStatus,
      boolean reviewRequired,
      String lastErrorCode) {}

  public record DatedRefund(Refund refund, Instant createdAt) {}

  public List<DatedRefund> forPayment(UUID payment, DataScope.Cursor cursor, int limit) {
    var s = DataScope.tenant();
    var query =
        """
        SELECT r.id,r.payment_id,r.amount,r.currency,r.status,r.accounting_status,
               COALESCE(o.review_required,false),o.last_error_code,r.created_at
        FROM refunds r LEFT JOIN refund_operations o ON o.refund_id=r.id
        WHERE r.organization_id=? AND r.environment=? AND r.payment_id=?
        """;
    var order = " ORDER BY r.created_at DESC,r.id DESC LIMIT ?";
    RowMapper<DatedRefund> mapper =
        (r, n) -> new DatedRefund(refund(r, n), r.getTimestamp(9).toInstant());
    if (cursor == null)
      return jdbc.query(query + order, mapper, s.id(), s.environment().name(), payment, limit);
    cursor.require("refunds:" + payment);
    return jdbc.query(
        query + " AND (r.created_at,r.id)<(?,?)" + order,
        mapper,
        s.id(),
        s.environment().name(),
        payment,
        Timestamp.from(cursor.createdAt()),
        cursor.id(),
        limit);
  }

  public Optional<Refund> find(UUID id) {
    var scope = DataScope.tenant();
    return jdbc
        .query(
            "SELECT r.id,r.payment_id,r.amount,r.currency,r.status,r.accounting_status,COALESCE(o.review_required,false) AS review_required,o.last_error_code FROM refunds r LEFT JOIN refund_operations o ON o.refund_id=r.id WHERE r.organization_id=? AND r.environment=? AND r.id=?",
            this::refund,
            scope.id(),
            scope.environment().name(),
            id)
        .stream()
        .findFirst();
  }

  private Refund refund(ResultSet r, int index) throws SQLException {
    return new Refund(
        r.getObject(1, UUID.class),
        r.getObject(2, UUID.class),
        r.getBigDecimal(3),
        r.getString(4),
        r.getString(5),
        r.getString(6),
        r.getBoolean(7),
        r.getString(8));
  }

  public UUID request(RefundRequestCommand command, String fingerprint) {
    DataScope.tenant();
    return jdbc.queryForObject(
        "SELECT refund_request(?,?,?,?,?,?)",
        UUID.class,
        command.paymentId(),
        command.amount().amount(),
        command.amount().currency(),
        command.key(),
        command.reason(),
        fingerprint);
  }

  public boolean cancel(UUID refundId) {
    DataScope.tenant();
    return Boolean.TRUE.equals(
        jdbc.queryForObject("SELECT refund_cancel_request(?)", Boolean.class, refundId));
  }

  public Optional<RefundCapacity> capacity(UUID paymentId) {
    var scope = DataScope.tenant();
    return jdbc
        .query(
            "SELECT * FROM merchant_refund_totals WHERE organization_id=? AND environment=? AND payment_id=?",
            (r, n) -> {
              String currency = r.getString("currency");
              return new RefundCapacity(
                  new Money(r.getBigDecimal("captured"), currency),
                  new Money(r.getBigDecimal("refunded"), currency),
                  new Money(r.getBigDecimal("reserved"), currency));
            },
            scope.id(),
            scope.environment().name(),
            paymentId)
        .stream()
        .findFirst();
  }
}
