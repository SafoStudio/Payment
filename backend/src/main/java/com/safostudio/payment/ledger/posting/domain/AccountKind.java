package com.safostudio.payment.ledger.posting.domain;

public enum AccountKind {
  PSP_PENDING(false),
  PSP_AVAILABLE(false),
  BANK(false),
  MERCHANT_PENDING(true),
  MERCHANT_AVAILABLE(true),
  MERCHANT_RISK_RESERVED(true),
  MERCHANT_REFUND_RESERVED(true),
  MERCHANT_PAYOUT_RESERVED(true),
  MERCHANT_RECEIVABLE(true),
  FEE_INCOME(false),
  FEE_EXPENSE(false);

  private final boolean merchant;

  AccountKind(boolean merchant) {
    this.merchant = merchant;
  }

  public boolean merchant() {
    return merchant;
  }
}
