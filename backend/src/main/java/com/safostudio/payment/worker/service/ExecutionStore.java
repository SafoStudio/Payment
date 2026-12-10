package com.safostudio.payment.worker.service;

import com.safostudio.payment.provider.adapter.ProviderResult;
import com.safostudio.payment.worker.domain.ExecutionPlan;
import com.safostudio.payment.worker.domain.WorkerLease;
import java.util.UUID;

/** Each domain owns its SQL commands; the worker never imports another module's repository. */
public interface ExecutionStore {
  String taskType();

  ExecutionPlan prepare(WorkerLease lease);

  boolean recordResult(
      WorkerLease lease, ExecutionPlan plan, ProviderResult result, long elapsedMillis);

  UUID post(WorkerLease lease);

  void postingFailed(WorkerLease lease);

  boolean acknowledge(WorkerLease lease);

  void heartbeat(WorkerLease lease);
}
