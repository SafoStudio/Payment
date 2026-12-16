package com.safostudio.payment.treasury.service;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.safostudio.payment.provider.adapter.ProviderResult;
import com.safostudio.payment.provider.service.TreasuryGateway;
import com.safostudio.payment.shared.exception.BusinessException;
import com.safostudio.payment.shared.security.ExecutionContext;
import com.safostudio.payment.shared.security.ExecutionTransactions;
import com.safostudio.payment.treasury.repository.TreasuryRepository;
import java.time.Instant;
import java.util.UUID;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;

class TreasuryServiceTest {
  private final TreasuryRepository repository = mock(TreasuryRepository.class);
  private final ExecutionTransactions tx = mock(ExecutionTransactions.class);
  private final TreasuryGateway gateway = mock(TreasuryGateway.class);
  private final TreasuryService treasury = new TreasuryService(repository, tx, gateway);
  private final UUID id = UUID.randomUUID();

  @Test
  void unknownDispatchActionCannotSubmitAPayout() {
    var work = executionWork("UNRECOGNIZED");
    assertThrows(IllegalStateException.class, () -> TreasuryWorker.perform(work, treasury));
    verifyNoInteractions(gateway);
    verify(repository).defer(id);
  }

  @Test
  void staleProviderResponseLeavesPostingAndSchedulingToTheCurrentWorker() {
    var work = executionWork("QUERY");
    when(gateway.payout(any(), any(), any())).thenReturn(ProviderResult.succeeded("bank-ref"));
    TreasuryWorker.perform(work, treasury);
    verify(repository).recordPayout(any(), eq("CONFIRMED_SUCCESS"), eq("bank-ref"));
    verify(repository, never()).post(any());
    verify(repository, never()).defer(any());
  }

  private TreasuryWorker.Work executionWork(String action) {
    var context = mock(ExecutionContext.class);
    when(tx.write(eq(context), any())).thenAnswer(call -> call.<Supplier<?>>getArgument(1).get());
    var plan =
        new TreasuryRepository.Plan(
            action,
            id,
            UUID.randomUUID(),
            1L,
            UUID.randomUUID(),
            "atlas-card-mock",
            "10.00",
            "USD",
            "beneficiary",
            null);
    when(repository.dispatch(id)).thenReturn(plan);
    return new TreasuryWorker.Work(id, "EXECUTE", context, null, null, null);
  }

  @Test
  void rejectsPeriodsThatCollapseAtProviderPrecisionBeforeAnyIo() {
    var from = Instant.EPOCH;
    var until = from.plusNanos(1);
    assertThrows(BusinessException.class, () -> treasury.requestImport(id, from, until, id));
    assertThrows(BusinessException.class, () -> treasury.importReport(id, id, from, until));
    verifyNoInteractions(repository, tx, gateway);
  }
}
