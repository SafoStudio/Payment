package com.safostudio.payment.provider.service;

import com.safostudio.payment.provider.adapter.mock.MockWebhookVerifier;
import com.safostudio.payment.provider.crypto.CryptoService;
import com.safostudio.payment.provider.repository.ProviderInboxRepository;
import com.safostudio.payment.shared.security.ExecutionContext;
import com.safostudio.payment.shared.security.ExecutionContexts;
import com.safostudio.payment.shared.security.ExecutionTransactions;
import com.safostudio.payment.shared.security.Permissions;
import java.io.IOException;
import java.io.InputStream;
import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.jspecify.annotations.NonNull;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronizationManager;

@Service
@RequiredArgsConstructor
public class MockWebhookGateway {
  private static final String MOCK_ADAPTER_SUFFIX = "-mock";

  private final ExecutionTransactions transactions;
  private final ProviderInboxRepository repository;
  private final CryptoService crypto;
  private final ProviderInbox inbox;
  private final ProviderInboxProcessor processor;

  public UUID receive(
      UUID trustedAccount, String provider, InputStream body, Map<String, List<String>> headers)
      throws IOException {
    var context = ExecutionContexts.require();
    if (context.environment() != ExecutionContext.Environment.SANDBOX
        || context.actor() != ExecutionContext.Actor.SERVICE
        || context.scope() != ExecutionContext.Scope.PLATFORM
        || !context.permissions().contains(Permissions.Platform.PROVIDER_EVENT_INGEST))
      throw new AccessDeniedException("Sandbox webhook service required");
    if (TransactionSynchronizationManager.isActualTransactionActive())
      throw new IllegalStateException("Webhook cannot inherit a transaction");
    var material =
        transactions.write(
            context,
            () -> {
              var key = repository.mockSigningKey(trustedAccount, provider + MOCK_ADAPTER_SUFFIX);
              String clear =
                  crypto.decrypt(
                      key.ciphertext(),
                      key.keyVersion(),
                      context.platformEntityId()
                          + "/SANDBOX/"
                          + trustedAccount
                          + "/webhook_secret");
              repository.mockSigningKey(trustedAccount, provider + MOCK_ADAPTER_SUFFIX);
              return new SigningMaterial(clear, key.version());
            });
    var intake =
        new ProviderWebhookIntake(
            inbox,
            new MockWebhookVerifier(trustedAccount, provider, material.secret(), Clock.systemUTC()),
            65536);
    var verified = intake.verify(body, headers);
    UUID receipt =
        transactions.write(
            context,
            () ->
                repository.receiveMock(
                    trustedAccount,
                    verified.delivery().event(),
                    verified.hash(),
                    provider + MOCK_ADAPTER_SUFFIX,
                    material.version()));
    if (context.permissions().contains(Permissions.Platform.PROVIDER_EVENT_PROCESS)) {
      String status = processor.route(receipt);
      if (status.equals("RETRY") || status.equals("RECEIVED")) throw new RetryRequired();
    }
    return receipt;
  }

  private record SigningMaterial(String secret, long version) {
    @Override
    public @NonNull String toString() {
      return "SigningMaterial[REDACTED]";
    }
  }

  /** The receipt is committed; request provider redelivery while routing is temporarily busy. */
  public static final class RetryRequired extends RuntimeException {
    public RetryRequired() {
      super("Mock inbox routing deferred");
    }
  }
}
