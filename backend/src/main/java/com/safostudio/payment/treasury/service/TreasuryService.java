package com.safostudio.payment.treasury.service;

import com.safostudio.payment.provider.adapter.ProviderResult;
import com.safostudio.payment.provider.service.TreasuryGateway;
import com.safostudio.payment.shared.cursor.ScopedCursorCodec;
import com.safostudio.payment.shared.exception.BusinessException;
import com.safostudio.payment.shared.money.CurrencyPolicy;
import com.safostudio.payment.shared.money.Money;
import com.safostudio.payment.shared.security.ExecutionContexts;
import com.safostudio.payment.shared.security.ExecutionTransactions;
import com.safostudio.payment.treasury.repository.TreasuryRepository;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.function.Supplier;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

@Service
@RequiredArgsConstructor
public class TreasuryService {
  private final TreasuryRepository repository;
  private final ExecutionTransactions tx;
  private final TreasuryGateway gateway;

  public record Page(List<TreasuryRepository.Entry> items, boolean hasMore, String nextCursor) {}

  public List<TreasuryRepository.Position> positions(UUID report) {
    return tx.read(ExecutionContexts.require(), () -> repository.positions(report));
  }

  public void refreshCase(UUID id) {
    write(() -> repository.refreshCase(id));
  }

  public UUID requestImport(UUID account, Instant from, Instant until, UUID reference) {
    validatePeriod(from, until);
    return write(
        () ->
            repository.requestImport(
                account, from.toEpochMilli(), until.toEpochMilli(), reference));
  }

  public void completeImport(UUID report) {
    write(() -> repository.importComplete(report));
  }

  public void defer(UUID id) {
    write(() -> repository.defer(id));
  }

  public void fundReport(UUID report) {
    var lines = tx.read(ExecutionContexts.require(), () -> repository.unfundedLines(report));
    for (var line : lines) fund(report, line);
  }

  public Page entries(TreasuryRepository.Resource resource, String after) {
    return tx.read(
        ExecutionContexts.require(),
        () -> {
          var rows =
              repository.list(
                  resource, ScopedCursorCodec.decode("treasury-" + resource.name(), after));
          var shown = rows.stream().limit(50).toList();
          boolean more = rows.size() > 50;
          return new Page(
              shown,
              more,
              more
                  ? ScopedCursorCodec.encode(
                      "treasury-" + resource.name(),
                      Instant.parse(shown.getLast().createdAt()),
                      shown.getLast().id())
                  : null);
        });
  }

  public List<TreasuryRepository.Batch> batches(UUID report) {
    return tx.read(ExecutionContexts.require(), () -> repository.batches(report));
  }

  public UUID destination(UUID binding, String reference, String currency) {
    return write(() -> repository.destination(binding, reference, currency));
  }

  public UUID reviewDestination(UUID id, long version, String verification, boolean revoke) {
    return write(() -> repository.reviewDestination(id, version, verification, revoke));
  }

  public UUID request(
      UUID binding, UUID destination, String amount, String currency, String key, String reason) {
    var money = Money.parse(amount, currency).positive();
    return write(
        () -> repository.request(binding, destination, money.amount(), currency, key, reason));
  }

  public UUID approve(UUID id, String hash) {
    return write(() -> repository.approve(id, hash));
  }

  public UUID prepare(UUID id) {
    return write(() -> repository.prepare(id));
  }

  public UUID reserve(UUID id) {
    return write(() -> repository.reserve(id));
  }

  public boolean cancel(UUID id) {
    return write(() -> repository.cancel(id));
  }

  public UUID approveReport(UUID id) {
    return write(() -> repository.approveReport(id));
  }

  public UUID fund(UUID id, int line) {
    return write(() -> repository.fund(id, line));
  }

  public UUID review(UUID id, long version, String reason, boolean repair) {
    return write(() -> repository.review(id, version, reason, repair));
  }

  public UUID repair(UUID id) {
    return write(() -> repository.repair(id));
  }

  public UUID hold(UUID org, UUID binding, String amount, String currency, String reason) {
    var money = Money.parse(amount, currency).positive();
    return write(() -> repository.hold(org, binding, money.amount(), currency, reason));
  }

  public UUID release(UUID id, String reason) {
    return write(() -> repository.release(id, reason));
  }

  public UUID recovery(UUID refund, UUID binding, String amount, String key, String reason) {
    return write(
        () ->
            repository.recovery(
                refund,
                binding,
                amount == null ? null : CurrencyPolicy.parse(amount),
                key,
                reason));
  }

  public UUID approveRecovery(UUID id) {
    return write(() -> repository.approveRecovery(id));
  }

  public UUID postRecovery(UUID id) {
    return write(() -> repository.postRecovery(id));
  }

  /** Explicit service entry point. A crash after dispatch always resumes with a query. */
  public void execute(UUID id) {
    var plan = write(() -> repository.dispatch(id));
    if (plan == null) return;
    switch (plan.action()) {
      case "RELEASE" -> write(() -> repository.releaseCancelled(id));
      case "ACCOUNTING" -> write(() -> repository.post(id));
      case "SUBMIT" -> executeProvider(plan, false);
      case "QUERY" -> executeProvider(plan, true);
      default -> throw new IllegalStateException("Unknown payout dispatch action");
    }
  }

  private void executeProvider(TreasuryRepository.Plan plan, boolean query) {
    var result =
        gateway.payout(
            plan.accountId(),
            plan.adapter(),
            new TreasuryGateway.PayoutRequest(
                plan.payoutId(),
                new BigDecimal(plan.amount()),
                plan.currency(),
                plan.beneficiaryReference(),
                plan.providerReference(),
                query));
    boolean recorded =
        write(
            () ->
                repository.recordPayout(plan, result.outcome().name(), result.providerReference()));
    if (recorded
        && (result.outcome() == ProviderResult.Outcome.CONFIRMED_SUCCESS
            || result.outcome() == ProviderResult.Outcome.FINAL_DECLINE))
      write(() -> repository.post(plan.payoutId()));
  }

  /**
   * Each page commits independently. Retrying the same report checks every prior line fingerprint.
   */
  public UUID importReport(UUID account, UUID report, Instant from, Instant until) {
    validatePeriod(from, until);
    var source = write(() -> repository.source(account));
    int offset = 0;
    while (true) {
      var page =
          gateway.report(
              account, source.adapter(), report, from.toEpochMilli(), until.toEpochMilli(), offset);
      write(
          () -> {
            repository.importPage(page);
            return null;
          });
      offset += page.lines().size();
      if (offset == page.total()) break;
    }
    return write(() -> repository.finish(report));
  }

  private static void validatePeriod(Instant from, Instant until) {
    if (from == null
        || until == null
        || from.isBefore(Instant.EPOCH)
        || until.isAfter(Instant.now())
        || !until.isAfter(from)
        || from.toEpochMilli() == until.toEpochMilli())
      throw BusinessException.validationError(
          "Closed, nonempty report interval in milliseconds required");
  }

  private <T> T write(Supplier<T> action) {
    return tx.write(ExecutionContexts.require(), action);
  }
}
