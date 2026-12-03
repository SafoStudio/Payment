package com.safostudio.payment.shared.security;

/** Domain readers delegate to the existing organization authority without module import cycles. */
public interface TenantAuthorization {
  void require(ExecutionContext context, String permission);
}
