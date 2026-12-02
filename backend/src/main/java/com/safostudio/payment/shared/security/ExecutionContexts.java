package com.safostudio.payment.shared.security;

import java.util.Objects;
import java.util.concurrent.Callable;
import java.util.function.Supplier;
import org.springframework.security.access.AccessDeniedException;

/** Explicit, lexically bounded propagation. Never inherits scope from a worker thread. */
public final class ExecutionContexts {
  private static final ThreadLocal<ExecutionContext> CURRENT = new ThreadLocal<>();

  private ExecutionContexts() {}

  public static ExecutionContext current() {
    return CURRENT.get();
  }

  public static ExecutionContext require() {
    var context = current();
    if (context == null) throw new AccessDeniedException("Execution scope required");
    return context;
  }

  public static void require(ExecutionContext.Scope scope, String permission) {
    var context = require();
    if (context.scope() != scope || !context.permissions().contains(permission))
      throw new AccessDeniedException("Access denied");
  }

  public static <T> T call(ExecutionContext context, Supplier<T> action) {
    Objects.requireNonNull(context);
    var previous = CURRENT.get();
    CURRENT.set(context);
    try {
      return action.get();
    } finally {
      if (previous == null) CURRENT.remove();
      else CURRENT.set(previous);
    }
  }

  /**
   * Capture at submission; the recipient must still reauthorize before a delayed business action.
   */
  public static <T> Callable<T> capture(Callable<T> action) {
    var context = require();
    return () -> callChecked(context, action);
  }

  public static <T> T callChecked(ExecutionContext context, Callable<T> action) throws Exception {
    Objects.requireNonNull(context);
    var previous = CURRENT.get();
    CURRENT.set(context);
    try {
      return action.call();
    } finally {
      if (previous == null) CURRENT.remove();
      else CURRENT.set(previous);
    }
  }
}
