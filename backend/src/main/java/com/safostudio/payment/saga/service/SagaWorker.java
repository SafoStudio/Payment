package com.safostudio.payment.saga.service;

import com.safostudio.payment.saga.domain.SagaInstance;
import com.safostudio.payment.saga.domain.SagaStatus;
import com.safostudio.payment.saga.repository.SagaRepository;
import com.safostudio.payment.shared.exception.BusinessException;
import com.safostudio.payment.shared.rls.RlsSystemContext;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

@Slf4j
@Component
public class SagaWorker {

  private static final int MAX_ATTEMPTS = 5;

  private final SagaRepository repository;
  private final Map<String, SagaHandler> handlers;
  private final TransactionTemplate transaction;
  private final TransactionTemplate stepTransaction;

  @Value("${payment.saga.batch-size:50}")
  private int batchSize;

  public SagaWorker(SagaRepository repository, List<SagaHandler> handlers,
                    PlatformTransactionManager manager) {
    this.repository = repository;
    this.handlers = handlers.stream()
            .collect(Collectors.toUnmodifiableMap(SagaHandler::sagaType, Function.identity()));
    this.transaction = new TransactionTemplate(manager);
    this.stepTransaction = new TransactionTemplate(manager);
    // Retain the queue lock while rolling back just the writes of a failed step.
    this.stepTransaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_NESTED);
  }

  @Scheduled(fixedDelayString = "${payment.saga.poll-interval:PT1S}")
  public void poll() {
    if (handlers.isEmpty()) {
      return;
    }
    try (RlsSystemContext ignored = RlsSystemContext.enter()) {
      for (int i = 0; i < batchSize; i++) {
        if (!Boolean.TRUE.equals(transaction.execute(status -> dispatchNext()))) {
          break;
        }
      }
    }
  }

  private boolean dispatchNext() {
    var next = repository.claimNext(handlers.keySet());
    if (next.isEmpty()) {
      return false;
    }

    SagaInstance saga = next.get();
    SagaHandler handler = handlers.get(saga.getSagaType());
    if (!saga.getTimeoutAt().isAfter(Instant.now())) {
      handler.finish(saga, SagaStatus.TIMED_OUT, "TIMEOUT");
    } else {
      execute(saga, handler);
    }
    repository.save(saga);
    return true;
  }

  private void execute(SagaInstance saga, SagaHandler handler) {
    try {
      stepTransaction.executeWithoutResult(status -> handler.execute(saga));
    } catch (BusinessException error) {
      log.warn("Saga {} rejected at {}: {}", saga.getId(), saga.getCurrentStep(), error.getMessage());
      handler.finish(saga, SagaStatus.FAILED, "PROCESSING_FAILED");
    } catch (RuntimeException error) {
      log.warn("Saga {} failed at {}", saga.getId(), saga.getCurrentStep(), error);
      if (saga.getAttempts() + 1 >= MAX_ATTEMPTS) {
        handler.finish(saga, SagaStatus.FAILED, "PROCESSING_FAILED");
      } else {
        saga.retry(error.getClass().getSimpleName(), Duration.ofSeconds(1L << saga.getAttempts()));
      }
    }
  }

}
