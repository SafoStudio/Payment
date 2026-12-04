package com.safostudio.payment.payment.domain;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.safostudio.payment.provider.adapter.ProviderRequest.Operation;
import com.safostudio.payment.provider.adapter.ProviderResult;
import com.safostudio.payment.provider.domain.ProviderAttempt;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class AccountingProgressTest {
  @Test
  void postingFailureAfterRemoteSuccessRetriesOnlyAccounting() {
    var remote =
        ProviderAttempt.plan(UUID.randomUUID(), UUID.randomUUID(), Operation.SALE)
            .dispatch()
            .observe(ProviderResult.succeeded("remote"));
    var accounting = AccountingProgress.NOT_REQUIRED.captureConfirmed().postingFailed();
    assertEquals(AccountingProgress.EXCEPTION, accounting);
    assertTrue(accounting.needsPosting());
    assertEquals(ProviderAttempt.NextAction.NONE, remote.nextAction());
    assertThrows(IllegalStateException.class, remote::dispatch);
    assertFalse(accounting.postingCommitted().needsPosting());
  }

  @Test
  void lostAcknowledgementOrStaleFailureCannotReopenACommittedPosting() {
    var posted = AccountingProgress.NOT_REQUIRED.captureConfirmed().postingCommitted();
    assertEquals(posted, posted.postingCommitted());
    assertEquals(posted, posted.captureConfirmed());
    assertEquals(posted, posted.postingFailed());
    assertFalse(posted.needsPosting());
    assertThrows(IllegalStateException.class, AccountingProgress.NOT_REQUIRED::postingCommitted);
    assertThrows(IllegalStateException.class, AccountingProgress.NOT_REQUIRED::postingFailed);
  }
}
