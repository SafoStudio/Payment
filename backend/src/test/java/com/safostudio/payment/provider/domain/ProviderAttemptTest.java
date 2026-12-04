package com.safostudio.payment.provider.domain;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.safostudio.payment.provider.adapter.ProviderRequest.Operation;
import com.safostudio.payment.provider.adapter.ProviderResult;
import com.safostudio.payment.provider.adapter.ProviderResult.Outcome;
import com.safostudio.payment.provider.domain.ProviderAttempt.NextAction;
import com.safostudio.payment.provider.domain.ProviderAttempt.State;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class ProviderAttemptTest {
  @Test
  void recoveryQueryNeedsAuthoritativeNonExecutionProofBeforeRetrying() {
    var interrupted = planned().dispatch();
    assertEquals(
        State.UNKNOWN,
        interrupted.observeQuery(ProviderResult.notSubmitted("QUERY_NOT_SENT")).state());
    assertEquals(
        State.RETRYABLE,
        interrupted.observeQuery(ProviderResult.notExecuted("AUTHORITATIVE_ABSENCE")).state());
    assertThrows(
        IllegalStateException.class,
        () -> interrupted.observe(ProviderResult.notExecuted("ABSENCE")));
    var known =
        interrupted
            .observe(new ProviderResult(Outcome.PENDING, null, null))
            .observe(ProviderResult.unknown("QUERY_LOST"));
    assertThrows(
        IllegalStateException.class,
        () -> known.observeQuery(ProviderResult.notExecuted("CONTRADICTORY_ABSENCE")));
  }

  private ProviderAttempt planned() {
    return ProviderAttempt.plan(UUID.randomUUID(), UUID.randomUUID(), Operation.SALE);
  }

  @Test
  void interruptedDispatchMustQueryEvenWithoutAResponseOrReference() {
    var ready = planned();
    var dispatched = ready.dispatch();
    assertEquals(State.READY, ready.state());
    assertEquals(NextAction.QUERY_SAME_OPERATION, dispatched.nextAction());
    assertThrows(IllegalStateException.class, dispatched::dispatch);
    var unknown = dispatched.observe(ProviderResult.unknown("READ_TIMEOUT"));
    assertEquals(State.UNKNOWN, unknown.state());
    assertEquals(ready.operationId(), unknown.operationId());
    assertEquals(ready.providerAccountId(), unknown.providerAccountId());
    assertThrows(IllegalStateException.class, unknown::dispatch);
    var success = unknown.observe(ProviderResult.succeeded("remote-1"));
    assertEquals(State.SUCCEEDED, success.state());
    assertEquals(NextAction.NONE, success.nextAction());
  }

  @Test
  void onlyDefinitiveNonSubmissionPermitsRetryAndItKeepsTheSameOperation() {
    var first = planned().dispatch();
    var retry = first.observe(ProviderResult.notSubmitted("CONNECT_REFUSED"));
    assertEquals(State.RETRYABLE, retry.state());
    assertEquals(NextAction.SUBMIT_SAME_OPERATION, retry.nextAction());
    var second = retry.dispatch();
    assertEquals(first.operationId(), second.operationId());
    assertEquals(first.providerAccountId(), second.providerAccountId());
    assertEquals(first.operation(), second.operation());
  }

  @Test
  void queryFailuresCannotTurnAnUnresolvedChargeIntoPermissionToSubmitAgain() {
    for (Outcome waiting :
        new Outcome[] {Outcome.UNKNOWN, Outcome.PENDING, Outcome.CUSTOMER_ACTION}) {
      var attempt =
          planned()
              .dispatch()
              .observe(
                  new ProviderResult(
                      waiting, null, waiting == Outcome.UNKNOWN ? "READ_TIMEOUT" : null));
      for (ProviderResult failedQuery :
          new ProviderResult[] {
            ProviderResult.notSubmitted("QUERY_CONNECT_REFUSED"),
            new ProviderResult(Outcome.CONFIGURATION_ERROR, null, "QUERY_CONFIG"),
            new ProviderResult(Outcome.VALIDATION_REJECTED, null, "QUERY_VALIDATION")
          }) {
        assertSame(attempt, attempt.observe(failedQuery));
        assertEquals(NextAction.QUERY_SAME_OPERATION, attempt.observe(failedQuery).nextAction());
      }
    }
  }

  @Test
  void terminalResultsAreStableAndContradictoryEvidenceRequiresReview() {
    var success = planned().dispatch().observe(ProviderResult.succeeded("remote-1"));
    assertSame(success, success.observe(ProviderResult.succeeded("remote-1")));
    assertSame(success, success.observe(ProviderResult.unknown("STALE_TIMEOUT")));
    assertSame(success, success.observe(new ProviderResult(Outcome.PENDING, null, null)));
    assertThrows(
        IllegalStateException.class, () -> success.observe(ProviderResult.succeeded("remote-2")));
    assertThrows(
        IllegalStateException.class,
        () -> success.observe(new ProviderResult(Outcome.FINAL_DECLINE, null, "DECLINED")));
    var declined =
        planned().dispatch().observe(new ProviderResult(Outcome.FINAL_DECLINE, null, "DECLINED"));
    assertThrows(
        IllegalStateException.class,
        () -> declined.observe(ProviderResult.succeeded("late-success")));
    assertThrows(IllegalStateException.class, declined::dispatch);
  }

  @Test
  void customerActionAndRemoteIdentitySurviveOutOfOrderOrMissingDetails() {
    var action =
        planned().dispatch().observe(new ProviderResult(Outcome.CUSTOMER_ACTION, "remote-1", null));
    assertSame(action, action.observe(new ProviderResult(Outcome.PENDING, null, null)));
    var unknown = action.observe(ProviderResult.unknown("QUERY_TIMEOUT"));
    assertEquals("remote-1", unknown.providerReference());
    assertThrows(
        IllegalStateException.class, () -> unknown.observe(ProviderResult.succeeded("other")));
    assertEquals(State.SUCCEEDED, unknown.observe(ProviderResult.succeeded("remote-1")).state());
  }

  @Test
  void rejectedRequestsAreTerminalAndUnsentAttemptsCannotReceiveEvidence() {
    var ready = planned();
    assertThrows(
        IllegalStateException.class, () -> ready.observe(ProviderResult.succeeded("remote")));
    for (Outcome rejected :
        new Outcome[] {Outcome.CONFIGURATION_ERROR, Outcome.VALIDATION_REJECTED}) {
      var attempt = ready.dispatch().observe(new ProviderResult(rejected, null, "REJECTED"));
      assertEquals(State.REJECTED, attempt.state());
      assertEquals(NextAction.NONE, attempt.nextAction());
    }
  }
}
