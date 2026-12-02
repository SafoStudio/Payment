package com.safostudio.payment.shared.security;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.time.Instant;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.Test;
import org.springframework.security.access.AccessDeniedException;

class ExecutionContextsTest {
  @Test
  void restoresOuterScopeAfterFailureAndClearsAfterCompletion() {
    var a = identity();
    var b = identity();
    ExecutionContexts.call(
        a,
        () -> {
          assertThrows(
              IllegalStateException.class,
              () ->
                  ExecutionContexts.call(
                      b,
                      () -> {
                        throw new IllegalStateException("failed action");
                      }));
          assertEquals(a, ExecutionContexts.require());
          return null;
        });
    assertNull(ExecutionContexts.current());
    assertThrows(AccessDeniedException.class, ExecutionContexts::require);
  }

  @Test
  void propagatesOnlyExplicitlyCapturedContextAndClearsReusedWorker() throws Exception {
    var context = identity();
    try (var worker = Executors.newSingleThreadExecutor()) {
      var captured =
          ExecutionContexts.call(
              context, () -> ExecutionContexts.capture(ExecutionContexts::require));
      assertEquals(context, worker.submit(captured).get());
      assertNull(worker.submit(ExecutionContexts::current).get());
      var failing =
          ExecutionContexts.call(
              context,
              () ->
                  ExecutionContexts.capture(
                      () -> {
                        throw new IllegalStateException("failed worker");
                      }));
      assertThrows(
          java.util.concurrent.ExecutionException.class, () -> worker.submit(failing).get());
      assertNull(worker.submit(ExecutionContexts::current).get());
    }
  }

  private static ExecutionContext identity() {
    return new ExecutionContext(
        ExecutionContext.Scope.IDENTITY,
        ExecutionContext.Actor.USER,
        UUID.randomUUID(),
        "identity@example.test",
        0,
        null,
        null,
        null,
        Set.of(),
        0,
        UUID.randomUUID().toString(),
        null,
        null,
        null,
        null,
        Instant.now());
  }
}
