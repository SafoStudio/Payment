package com.safostudio.payment.worker.service;

import com.safostudio.payment.worker.domain.WorkerLease;
import com.safostudio.payment.worker.repository.WorkerClaims;
import java.sql.SQLException;
import java.util.Optional;
import java.util.UUID;
import javax.sql.DataSource;

/**
 * SANDBOX payment/refund queue port; domain modules do not import the worker repository or claim
 * LIVE.
 */
public final class ExecutionQueue {
  private final WorkerClaims claims;

  public ExecutionQueue(DataSource queue) {
    claims = new WorkerClaims(queue);
  }

  public Optional<WorkerLease> claim(UUID service, int seconds) throws SQLException {
    return claims.claimMerchant(service, seconds);
  }
}
