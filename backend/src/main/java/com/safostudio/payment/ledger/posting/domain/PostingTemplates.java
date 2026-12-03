package com.safostudio.payment.ledger.posting.domain;

import com.safostudio.payment.ledger.posting.domain.PostingPlan.Book;
import com.safostudio.payment.ledger.posting.domain.PostingPlan.Line;
import com.safostudio.payment.ledger.posting.domain.PostingPlan.Side;
import com.safostudio.payment.shared.money.Money;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/** Pure templates. Execution must independently verify scope, evidence, reserves and funding. */
public final class PostingTemplates {
  private PostingTemplates() {}

  public static PostingPlan capture(Book book, UUID org, String reference, Money gross) {
    return transfer(
        book, org, reference, AccountKind.PSP_PENDING, AccountKind.MERCHANT_PENDING, gross);
  }

  /** Full funding confirmation; PSP fee is borne by this merchant, not another tenant. */
  public static PostingPlan funding(
      Book book, UUID org, String reference, Money gross, Money providerFee, Money platformFee) {
    gross.positive();
    var funded = gross.subtract(providerFee);
    var available = funded.subtract(platformFee);
    var lines = new ArrayList<Line>();
    add(lines, AccountKind.PSP_AVAILABLE, org, Side.DEBIT, funded);
    add(lines, AccountKind.MERCHANT_PENDING, org, Side.DEBIT, gross);
    add(lines, AccountKind.PSP_PENDING, org, Side.CREDIT, gross);
    add(lines, AccountKind.MERCHANT_AVAILABLE, org, Side.CREDIT, available);
    add(lines, AccountKind.FEE_INCOME, org, Side.CREDIT, platformFee);
    return new PostingPlan(book, org, reference, lines);
  }

  public static PostingPlan reservePayout(Book book, UUID org, String reference, Money amount) {
    return transfer(
        book,
        org,
        reference,
        AccountKind.MERCHANT_AVAILABLE,
        AccountKind.MERCHANT_PAYOUT_RESERVED,
        amount);
  }

  public static PostingPlan releasePayout(Book book, UUID org, String reference, Money amount) {
    return transfer(
        book,
        org,
        reference,
        AccountKind.MERCHANT_PAYOUT_RESERVED,
        AccountKind.MERCHANT_AVAILABLE,
        amount);
  }

  public static PostingPlan confirmPayout(Book book, UUID org, String reference, Money amount) {
    return transfer(
        book,
        org,
        reference,
        AccountKind.MERCHANT_PAYOUT_RESERVED,
        AccountKind.PSP_AVAILABLE,
        amount);
  }

  public static PostingPlan reserveRefund(Book book, UUID org, String reference, Money amount) {
    return transfer(
        book,
        org,
        reference,
        AccountKind.MERCHANT_AVAILABLE,
        AccountKind.MERCHANT_REFUND_RESERVED,
        amount);
  }

  public static PostingPlan releaseRefund(Book book, UUID org, String reference, Money amount) {
    return transfer(
        book,
        org,
        reference,
        AccountKind.MERCHANT_REFUND_RESERVED,
        AccountKind.MERCHANT_AVAILABLE,
        amount);
  }

  public static PostingPlan confirmRefund(Book book, UUID org, String reference, Money amount) {
    return transfer(
        book,
        org,
        reference,
        AccountKind.MERCHANT_REFUND_RESERVED,
        AccountKind.PSP_AVAILABLE,
        amount);
  }

  private static PostingPlan transfer(
      Book book, UUID org, String reference, AccountKind debit, AccountKind credit, Money amount) {
    amount.positive();
    var lines = new ArrayList<Line>();
    add(lines, debit, org, Side.DEBIT, amount);
    add(lines, credit, org, Side.CREDIT, amount);
    return new PostingPlan(book, org, reference, lines);
  }

  private static void add(
      List<Line> lines, AccountKind account, UUID org, Side side, Money amount) {
    if (amount.amount().signum() > 0)
      lines.add(new Line(account, account.merchant() ? org : null, side, amount));
  }
}
