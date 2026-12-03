package com.safostudio.payment.ledger.posting;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.safostudio.payment.ledger.posting.domain.AccountKind;
import com.safostudio.payment.ledger.posting.domain.PostingPlan;
import com.safostudio.payment.ledger.posting.domain.PostingPlan.Book;
import com.safostudio.payment.ledger.posting.domain.PostingPlan.Line;
import com.safostudio.payment.ledger.posting.domain.PostingPlan.Side;
import com.safostudio.payment.ledger.posting.domain.PostingTemplates;
import com.safostudio.payment.shared.exception.BusinessException;
import com.safostudio.payment.shared.money.Money;
import com.safostudio.payment.shared.security.ExecutionContext.Environment;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class PostingTemplatesTest {
  private final UUID org = UUID.randomUUID();
  private final Book book =
      new Book(UUID.randomUUID(), UUID.randomUUID(), Environment.SANDBOX, "EUR");

  private static Money eur(String value) {
    return Money.parse(value, "EUR");
  }

  @Test
  void captureFundingAndPayoutLeaveOneAssetOneIncomeAndNoMerchantLiability() {
    var plans =
        List.of(
            PostingTemplates.capture(book, org, "capture:1", eur("100")),
            PostingTemplates.funding(book, org, "funding:1", eur("100"), eur("3"), eur("1")),
            PostingTemplates.reservePayout(book, org, "reserve:1", eur("96")),
            PostingTemplates.confirmPayout(book, org, "payout:1", eur("96")));
    var balances = new EnumMap<AccountKind, BigDecimal>(AccountKind.class);
    for (var plan : plans) {
      for (var line : plan.lines()) {
        balances.merge(
            line.account(),
            line.side() == Side.DEBIT ? line.value().amount() : line.value().amount().negate(),
            BigDecimal::add);
        if (!line.account().merchant()) assertNull(line.organizationId());
        else assertEquals(org, line.organizationId());
      }
    }
    assertEquals(0, balances.get(AccountKind.PSP_PENDING).compareTo(BigDecimal.ZERO));
    assertEquals(0, balances.get(AccountKind.PSP_AVAILABLE).compareTo(BigDecimal.ONE));
    assertEquals(0, balances.get(AccountKind.FEE_INCOME).compareTo(BigDecimal.ONE.negate()));
    for (var kind :
        List.of(
            AccountKind.MERCHANT_PENDING,
            AccountKind.MERCHANT_AVAILABLE,
            AccountKind.MERCHANT_PAYOUT_RESERVED))
      assertEquals(0, balances.get(kind).compareTo(BigDecimal.ZERO));
  }

  @Test
  void zeroFeesProduceNoZeroLinesAndOverdrawnFundingIsRejected() {
    var plan = PostingTemplates.funding(book, org, "funding:zero", eur("100"), eur("0"), eur("0"));
    assertEquals(4, plan.lines().size());
    assertEquals(
        4,
        PostingTemplates.funding(
                book, org, "funding:maximum", eur("999999999999999.99"), eur("0"), eur("0"))
            .lines()
            .size());
    assertThrows(
        BusinessException.class,
        () ->
            PostingTemplates.funding(
                book, org, "funding:overdrawn", eur("100"), eur("99"), eur("2")));
    assertThrows(
        BusinessException.class,
        () ->
            PostingTemplates.funding(
                book, org, "funding:currency", eur("100"), Money.parse("3", "USD"), eur("1")));
  }

  @Test
  void plansRejectCrossOrganizationCurrencyAndUnbalancedEntries() {
    var debit = new Line(AccountKind.PSP_AVAILABLE, null, Side.DEBIT, eur("10"));
    assertThrows(
        BusinessException.class,
        () ->
            new PostingPlan(
                book,
                org,
                "foreign-org",
                List.of(
                    debit,
                    new Line(
                        AccountKind.MERCHANT_AVAILABLE,
                        UUID.randomUUID(),
                        Side.CREDIT,
                        eur("10")))));
    assertThrows(
        BusinessException.class,
        () ->
            new PostingPlan(
                book,
                org,
                "foreign-currency",
                List.of(
                    debit,
                    new Line(
                        AccountKind.MERCHANT_AVAILABLE,
                        org,
                        Side.CREDIT,
                        Money.parse("10", "USD")))));
    assertThrows(
        BusinessException.class,
        () ->
            new PostingPlan(
                book,
                org,
                "unbalanced",
                List.of(
                    debit,
                    new Line(AccountKind.MERCHANT_AVAILABLE, org, Side.CREDIT, eur("9.99")))));
    assertThrows(
        BusinessException.class,
        () -> new Line(AccountKind.PSP_AVAILABLE, org, Side.DEBIT, eur("1")));
  }

  @Test
  void constructionFreezesEntriesAndRequiresStableBusinessReference() {
    var lines = new ArrayList<>(PostingTemplates.capture(book, org, "capture", eur("10")).lines());
    var plan = new PostingPlan(book, org, "capture:immutable", lines);
    lines.clear();
    assertEquals(2, plan.lines().size());
    assertThrows(UnsupportedOperationException.class, () -> plan.lines().clear());
    assertThrows(BusinessException.class, () -> new PostingPlan(book, org, " ", plan.lines()));
  }

  @Test
  void failedPayoutAndRefundReleaseTheirOwnReservationWithoutTouchingPspAssets() {
    for (var pair :
        List.of(
            List.of(
                PostingTemplates.reservePayout(book, org, "payout:reserve", eur("10")),
                PostingTemplates.releasePayout(book, org, "payout:release", eur("10"))),
            List.of(
                PostingTemplates.reserveRefund(book, org, "refund:reserve", eur("10")),
                PostingTemplates.releaseRefund(book, org, "refund:release", eur("10"))))) {
      var balances = new EnumMap<AccountKind, BigDecimal>(AccountKind.class);
      for (var plan : pair)
        for (var line : plan.lines())
          balances.merge(
              line.account(),
              line.side() == Side.DEBIT ? line.value().amount() : line.value().amount().negate(),
              BigDecimal::add);
      for (var balance : balances.values()) assertEquals(0, balance.compareTo(BigDecimal.ZERO));
      assertNull(balances.get(AccountKind.PSP_AVAILABLE));
    }
  }
}
