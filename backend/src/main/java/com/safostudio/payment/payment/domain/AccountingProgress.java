package com.safostudio.payment.payment.domain;

/** Capture accounting is independent of PSP execution and makes no settlement assertion. */
public enum AccountingProgress {
  NOT_REQUIRED,
  POSTING_REQUIRED,
  EXCEPTION,
  POSTED;

  public AccountingProgress captureConfirmed() {
    return this == NOT_REQUIRED ? POSTING_REQUIRED : this;
  }

  public AccountingProgress postingFailed() {
    if (this == NOT_REQUIRED) throw new IllegalStateException("Capture not confirmed");
    return this == POSTED ? POSTED : EXCEPTION;
  }

  /** Call only after the permanent ledger effect is committed or recovered by its effect key. */
  public AccountingProgress postingCommitted() {
    if (this == NOT_REQUIRED) throw new IllegalStateException("Capture not confirmed");
    return POSTED;
  }

  public boolean needsPosting() {
    return this == POSTING_REQUIRED || this == EXCEPTION;
  }
}
