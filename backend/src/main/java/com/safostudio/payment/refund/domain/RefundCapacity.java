package com.safostudio.payment.refund.domain;

import com.safostudio.payment.shared.exception.BusinessException;
import com.safostudio.payment.shared.exception.ErrorCode;
import com.safostudio.payment.shared.money.Money;
import java.util.Objects;

/** Refundable principal quota. This is not merchant available money or PSP liquidity. */
public record RefundCapacity(Money captured, Money refunded, Money reserved) {
  public enum Summary {
    NOT_REFUNDED,
    PARTIALLY_REFUNDED,
    FULLY_REFUNDED
  }

  public RefundCapacity {
    Objects.requireNonNull(captured);
    Objects.requireNonNull(refunded);
    Objects.requireNonNull(reserved);
    if (!captured.currency().equals(refunded.currency())
        || !captured.currency().equals(reserved.currency()))
      throw BusinessException.validationError("Refund capacity currency mismatch");
    if (refunded.amount().add(reserved.amount()).compareTo(captured.amount()) > 0)
      throw new BusinessException(ErrorCode.CONFLICT, "Refund capacity requires accounting review");
  }

  public Money refundable() {
    return captured.subtract(refunded).subtract(reserved);
  }

  public void require(Money requested) {
    requested.positive();
    if (!captured.currency().equals(requested.currency()))
      throw BusinessException.validationError("Refund currency mismatch");
    if (requested.amount().compareTo(refundable().amount()) > 0)
      throw new BusinessException(
          ErrorCode.CONFLICT, "Refund exceeds captured refundable capacity");
  }

  public Summary summary() {
    if (refunded.amount().signum() == 0) return Summary.NOT_REFUNDED;
    return refunded.amount().compareTo(captured.amount()) == 0
        ? Summary.FULLY_REFUNDED
        : Summary.PARTIALLY_REFUNDED;
  }
}
