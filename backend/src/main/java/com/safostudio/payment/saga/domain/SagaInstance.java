package com.safostudio.payment.saga.domain;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;
import org.springframework.data.annotation.Id;
import org.springframework.data.annotation.Version;
import org.springframework.data.relational.core.mapping.Table;

import java.time.Duration;
import java.time.Instant;
import java.util.UUID;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@Table("saga_instances")
public class SagaInstance {

  @Id
  private UUID id;

  @Version
  private Long version;

  private String aggregateType;
  private UUID aggregateId;
  private String sagaType;
  private SagaStatus status;
  private SagaStep currentStep;
  private int attempts;
  private Instant nextAttemptAt;
  private Instant timeoutAt;
  private String lastError;
  private String payload;
  private Instant createdAt;
  private Instant updatedAt;

  public static SagaInstance create(String sagaType, String aggregateType, UUID aggregateId, String payload) {
    Instant now = Instant.now();
    return SagaInstance.builder()
            .id(UUID.randomUUID())
            .aggregateType(aggregateType)
            .aggregateId(aggregateId)
            .sagaType(sagaType)
            .status(SagaStatus.RUNNING)
            .currentStep(SagaStep.INITIATE)
            .payload(payload)
            .createdAt(now)
            .updatedAt(now)
            .build();
  }

  public boolean isAwaitingDispatch() {
    return status == SagaStatus.RUNNING && currentStep == SagaStep.INITIATE && nextAttemptAt == null;
  }

  public void enqueue(Duration timeout) {
    if (!isAwaitingDispatch()) {
      throw new IllegalStateException("Saga is not awaiting dispatch: " + id);
    }
    Instant now = Instant.now();
    nextAttemptAt = now;
    timeoutAt = now.plus(timeout);
    updatedAt = now;
  }

  public void advanceTo(SagaStep step, String payload) {
    currentStep = step;
    this.payload = payload;
    attempts = 0;
    lastError = null;
    defer(Duration.ZERO);
  }

  public void defer(Duration delay) {
    updatedAt = Instant.now();
    nextAttemptAt = updatedAt.plus(delay);
  }

  public void retry(String error, Duration delay) {
    attempts++;
    lastError = truncate(error);
    defer(delay);
  }

  public void finish(SagaStatus status, String error, String payload) {
    this.status = status;
    this.lastError = truncate(error);
    this.payload = payload;
    this.nextAttemptAt = null;
    this.updatedAt = Instant.now();
  }

  private static String truncate(String error) {
    return error == null || error.length() <= 2000 ? error : error.substring(0, 2000);
  }
}
