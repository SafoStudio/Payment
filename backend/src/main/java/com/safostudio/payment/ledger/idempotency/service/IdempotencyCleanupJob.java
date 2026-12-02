package com.safostudio.payment.ledger.idempotency.service;

import com.safostudio.payment.ledger.idempotency.repository.IdempotencyRepository;
import java.time.Instant;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

@Slf4j
@Component
@RequiredArgsConstructor
public class IdempotencyCleanupJob {

  private final IdempotencyRepository idempotencyRepository;

  @Transactional
  public void cleanupExpiredKeys() {
    Instant now = Instant.now();
    idempotencyRepository.deleteExpired(now);
    log.debug("Cleaned up expired idempotency keys at {}", now);
  }
}
