package com.safostudio.payment.fee.domain;

import com.safostudio.payment.shared.exception.BusinessException;
import com.safostudio.payment.shared.money.CurrencyPolicy;
import com.safostudio.payment.shared.money.Money;
import java.math.BigDecimal;
import java.util.UUID;

/** Calculates already selected terms; never chooses another tenant or global fallback. */
public final class FeeCalculator {
  private FeeCalculator() {}

  public record Terms(
      UUID agreementId, long version, String currency, BigDecimal fixed, BigDecimal percentage) {
    public Terms {
      CurrencyPolicy.scale(currency);
      if (agreementId == null
          || version < 0
          || fixed == null
          || percentage == null
          || fixed.signum() < 0
          || fixed.compareTo(CurrencyPolicy.MAX_AMOUNT) > 0
          || fixed.scale() > 4
          || percentage.signum() < 0
          || percentage.compareTo(new BigDecimal("100")) > 0
          || percentage.scale() > 6) throw BusinessException.validationError("Invalid fee terms");
    }
  }

  public record Snapshot(
      UUID agreementId,
      long version,
      String currency,
      String fixed,
      String percentage,
      String rounding,
      String gross,
      String fee) {}

  public record Quote(Money fee, Money net, Snapshot snapshot) {}

  public static Quote quote(Money gross, Terms terms) {
    if (gross == null || terms == null || !gross.currency().equals(terms.currency()))
      throw BusinessException.validationError("Fee currency mismatch");
    gross.positive();
    var raw = terms.fixed().add(gross.amount().multiply(terms.percentage()).movePointLeft(2));
    var fee = CurrencyPolicy.fee(raw, gross.currency());
    var net = gross.subtract(fee);
    return new Quote(
        fee,
        net,
        new Snapshot(
            terms.agreementId(),
            terms.version(),
            terms.currency(),
            terms.fixed().toPlainString(),
            terms.percentage().toPlainString(),
            CurrencyPolicy.FEE_ROUNDING.name(),
            gross.decimal(),
            fee.decimal()));
  }
}
