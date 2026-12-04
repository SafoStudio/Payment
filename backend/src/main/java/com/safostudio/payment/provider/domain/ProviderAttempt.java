package com.safostudio.payment.provider.domain;

import com.safostudio.payment.provider.adapter.ProviderRequest.Operation;
import com.safostudio.payment.provider.adapter.ProviderResult;
import java.util.Objects;
import java.util.UUID;

/** Pure transition rules; persistence must apply these under a version/fence check. */
public final class ProviderAttempt {
  public enum State {
    READY,
    IN_FLIGHT,
    RETRYABLE,
    PENDING,
    CUSTOMER_ACTION,
    UNKNOWN,
    SUCCEEDED,
    DECLINED,
    REJECTED
  }

  public enum NextAction {
    SUBMIT_SAME_OPERATION,
    QUERY_SAME_OPERATION,
    NONE
  }

  private final UUID operationId;
  private final UUID providerAccountId;
  private final Operation operation;
  private final State state;
  private final String providerReference;
  private final boolean providerKnown;

  private ProviderAttempt(
      UUID operationId,
      UUID providerAccountId,
      Operation operation,
      State state,
      String reference,
      boolean providerKnown) {
    this.operationId = Objects.requireNonNull(operationId);
    this.providerAccountId = Objects.requireNonNull(providerAccountId);
    this.operation = Objects.requireNonNull(operation);
    this.state = state;
    this.providerReference = reference;
    this.providerKnown = providerKnown;
  }

  public static ProviderAttempt plan(
      UUID operationId, UUID providerAccountId, Operation operation) {
    return new ProviderAttempt(operationId, providerAccountId, operation, State.READY, null, false);
  }

  /** Persist IN_FLIGHT before network I/O. Recovery of IN_FLIGHT must query, never reroute. */
  public ProviderAttempt dispatch() {
    if (nextAction() != NextAction.SUBMIT_SAME_OPERATION)
      throw new IllegalStateException("Attempt cannot be submitted");
    return with(State.IN_FLIGHT, providerReference);
  }

  /** Same rule for initiation, status and future authenticated webhook evidence. */
  public ProviderAttempt observe(ProviderResult result) {
    return observe(result, false);
  }

  public ProviderAttempt observeQuery(ProviderResult result) {
    return observe(result, true);
  }

  private ProviderAttempt observe(ProviderResult result, boolean query) {
    Objects.requireNonNull(result);
    if (state == State.READY) throw new IllegalStateException("Attempt has not been dispatched");
    String reference = result.providerReference();
    if (providerReference != null && reference != null && !providerReference.equals(reference))
      throw new IllegalStateException("Conflicting provider reference requires review");
    if (reference == null) reference = providerReference;
    State target =
        switch (result.outcome()) {
          case CONFIRMED_SUCCESS -> State.SUCCEEDED;
          case FINAL_DECLINE -> State.DECLINED;
          case PENDING -> State.PENDING;
          case CUSTOMER_ACTION -> State.CUSTOMER_ACTION;
          case UNKNOWN -> State.UNKNOWN;
          case TRANSIENT_FAILURE, NOT_EXECUTED -> State.RETRYABLE;
          case CONFIGURATION_ERROR, VALIDATION_REJECTED -> State.REJECTED;
        };
    if (result.outcome() == ProviderResult.Outcome.NOT_EXECUTED && (!query || providerKnown))
      throw new IllegalStateException("Conflicting non-execution proof requires review");
    if (terminal()) {
      if (target != state && terminal(target))
        throw new IllegalStateException("Conflicting terminal evidence requires review");
      return this;
    }
    if (result.outcome() == ProviderResult.Outcome.NOT_EXECUTED) {
      return with(State.RETRYABLE, null);
    }
    if (query && (target == State.RETRYABLE || target == State.REJECTED))
      return state == State.IN_FLIGHT ? with(State.UNKNOWN, providerReference) : this;
    // A failed query or stale pre-submission error cannot prove a previously sent charge failed.
    if ((target == State.RETRYABLE || target == State.REJECTED)
        && (state == State.UNKNOWN || state == State.PENDING || state == State.CUSTOMER_ACTION))
      return this;
    // A poll's PENDING must not erase an already known customer action.
    if (state == State.CUSTOMER_ACTION && target == State.PENDING) return this;
    if (target == state && Objects.equals(reference, providerReference)) return this;
    return with(target, reference);
  }

  public NextAction nextAction() {
    return switch (state) {
      case READY, RETRYABLE -> NextAction.SUBMIT_SAME_OPERATION;
      case IN_FLIGHT, UNKNOWN, PENDING, CUSTOMER_ACTION -> NextAction.QUERY_SAME_OPERATION;
      case SUCCEEDED, DECLINED, REJECTED -> NextAction.NONE;
    };
  }

  public boolean terminal() {
    return terminal(state);
  }

  private static boolean terminal(State value) {
    return value == State.SUCCEEDED || value == State.DECLINED || value == State.REJECTED;
  }

  private ProviderAttempt with(State next, String reference) {
    return new ProviderAttempt(
        operationId,
        providerAccountId,
        operation,
        next,
        reference,
        providerKnown
            || reference != null
            || next == State.PENDING
            || next == State.CUSTOMER_ACTION
            || next == State.SUCCEEDED
            || next == State.DECLINED);
  }

  public UUID operationId() {
    return operationId;
  }

  public UUID providerAccountId() {
    return providerAccountId;
  }

  public Operation operation() {
    return operation;
  }

  public State state() {
    return state;
  }

  public String providerReference() {
    return providerReference;
  }
}
