package com.safostudio.payment.ledger.posting.domain;

import com.safostudio.payment.shared.exception.BusinessException;
import com.safostudio.payment.shared.money.CurrencyPolicy;
import com.safostudio.payment.shared.money.Money;
import com.safostudio.payment.shared.security.ExecutionContext.Environment;
import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;

/** An accounting proposal, not an authorization or a persisted journal. */
public record PostingPlan(
    Book book, UUID organizationId, String businessReference, List<Line> lines) {
  public enum Side {
    DEBIT,
    CREDIT
  }

  public record Book(UUID id, UUID platformEntityId, Environment environment, String currency) {
    public Book {
      if (id == null || platformEntityId == null || environment == null)
        throw BusinessException.validationError("Explicit platform book required");
      CurrencyPolicy.scale(currency);
    }
  }

  public record Line(AccountKind account, UUID organizationId, Side side, Money value) {
    public Line {
      if (account == null
          || side == null
          || value == null
          || account.merchant() == (organizationId == null))
        throw BusinessException.validationError("Invalid account attribution");
      value.positive();
    }
  }

  public PostingPlan {
    if (book == null
        || organizationId == null
        || businessReference == null
        || businessReference.isBlank()
        || businessReference.length() > 200
        || lines == null
        || lines.size() < 2) throw BusinessException.validationError("Incomplete posting plan");
    lines = List.copyOf(lines);
    BigDecimal debit = BigDecimal.ZERO;
    BigDecimal credit = BigDecimal.ZERO;
    for (var line : lines) {
      if (!book.currency().equals(line.value().currency())
          || line.organizationId() != null && !organizationId.equals(line.organizationId()))
        throw BusinessException.validationError("Cross-currency or cross-organization posting");
      if (line.side() == Side.DEBIT) debit = debit.add(line.value().amount());
      else credit = credit.add(line.value().amount());
    }
    if (debit.compareTo(credit) != 0)
      throw BusinessException.validationError("Journal must balance");
    if (debit.signum() <= 0)
      throw BusinessException.validationError("Journal amount must be positive");
  }
}
