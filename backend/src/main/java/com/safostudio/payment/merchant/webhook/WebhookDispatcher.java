package com.safostudio.payment.merchant.webhook;

import com.safostudio.payment.provider.crypto.CryptoService;
import com.safostudio.payment.shared.security.ExecutionContexts;
import java.sql.SQLException;
import java.util.UUID;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** All network I/O happens after queue transactions commit and before a fenced acknowledgement. */
public final class WebhookDispatcher {
  private final WebhookQueue queue;
  private final WebhookTransport transport;
  private final CryptoService crypto;

  public WebhookDispatcher(WebhookQueue queue, WebhookTransport transport, CryptoService crypto) {
    this.queue = queue;
    this.transport = transport;
    this.crypto = crypto;
  }

  public boolean runOnce(UUID worker) throws SQLException {
    outsideTransaction();
    var claim = queue.claim(worker);
    return claim.isPresent() && dispatch(worker, claim.orElseThrow());
  }

  public boolean dispatch(UUID worker, WebhookQueue.Claim claim) throws SQLException {
    outsideTransaction();
    if (!queue.current(worker, claim)) return false;
    WebhookTransport.Result result;
    String secret;
    try {
      secret =
          crypto.decrypt(
              claim.ciphertext(),
              claim.masterVersion(),
              WebhookSignatures.aad(
                  claim.organizationId(),
                  claim.environment().name(),
                  claim.endpointId(),
                  claim.signingVersion()));
    } catch (IllegalStateException unavailable) {
      return queue.finish(worker, claim, new WebhookTransport.Result(null, "KEY_UNAVAILABLE", 0));
    }
    result =
        transport.send(
            new WebhookTransport.Delivery(
                claim.url(),
                claim.environment(),
                claim.eventId(),
                claim.deliveryId(),
                claim.endpointId(),
                claim.signingVersion(),
                secret,
                claim.body()));
    return queue.finish(worker, claim, result);
  }

  private static void outsideTransaction() {
    if (ExecutionContexts.current() != null
        || TransactionSynchronizationManager.isActualTransactionActive())
      throw new IllegalStateException("Webhook dispatcher requires an independent worker boundary");
  }
}
