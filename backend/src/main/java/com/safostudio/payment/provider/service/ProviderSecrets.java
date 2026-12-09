package com.safostudio.payment.provider.service;

import com.safostudio.payment.ledger.audit.service.AuditLogService;
import com.safostudio.payment.provider.crypto.CryptoService;
import com.safostudio.payment.provider.repository.ProviderSecretRepository;
import com.safostudio.payment.shared.exception.BusinessException;
import com.safostudio.payment.shared.security.DataScope;
import com.safostudio.payment.shared.security.ExecutionContext;
import com.safostudio.payment.shared.security.ExecutionContexts;
import com.safostudio.payment.shared.security.Permissions;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.jspecify.annotations.NonNull;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;

@Service
@RequiredArgsConstructor
public class ProviderSecrets {
  private final ProviderService providers;
  private final ProviderSecretRepository repository;
  private final CryptoService crypto;
  private final AuditLogService audit;

  /** Write-only input; never include values in toString, audit, outbox or responses. */
  public record RotateInput(UUID accountId, String name, String value, long expectedVersion) {
    @Override
    public @NonNull String toString() {
      return "RotateInput[REDACTED]";
    }
  }

  public List<ProviderSecretRepository.Metadata> metadata(UUID account) {
    return providers.platform(
        Permissions.Platform.PROVIDER_SECRET_MANAGE, false, () -> repository.metadata(account));
  }

  public boolean rotate(RotateInput input) {
    return providers.platform(
        Permissions.Platform.PROVIDER_SECRET_MANAGE,
        true,
        () -> {
          name(input.name());
          if (input.expectedVersion() < -1
              || input.value() == null
              || input.value().isBlank()
              || input.value().length() > 8192)
            throw BusinessException.validationError("Invalid secret command");
          var encrypted = crypto.encrypt(input.value(), aad(input.accountId(), input.name()));
          changed(
              repository.write(
                  input.accountId(),
                  input.name(),
                  encrypted.ciphertext(),
                  encrypted.keyVersion(),
                  input.expectedVersion(),
                  false));
          return true;
        });
  }

  public boolean revoke(UUID account, String name, long version) {
    return providers.platform(
        Permissions.Platform.PROVIDER_SECRET_MANAGE,
        true,
        () -> {
          name(name);
          if (version < 0) throw BusinessException.validationError("Invalid secret version");
          changed(repository.write(account, name, null, 1, version, true));
          return true;
        });
  }

  /** Atomic per account; failed decrypt or CAS leaves all secrets unchanged. */
  public int reencrypt(UUID account) {
    return providers.platform(
        Permissions.Platform.PROVIDER_SECRET_MANAGE,
        true,
        () -> {
          int count = 0;
          for (var row : repository.ciphertexts(account, false)) {
            String aad = aad(account, row.credentialKey());
            var encrypted =
                crypto.encrypt(crypto.decrypt(row.ciphertext(), row.keyVersion(), aad), aad);
            changed(
                repository.write(
                    account,
                    row.credentialKey(),
                    encrypted.ciphertext(),
                    encrypted.keyVersion(),
                    row.version(),
                    false));
            count++;
          }
          audit.recordAction(account, "PROVIDER_SECRETS_REENCRYPTED");
          return count;
        });
  }

  /**
   * No controller exposes this capability. Only an owner-provisioned PLATFORM SERVICE grant can
   * invoke it; the returned secret holder is consumed inside the provider module.
   */
  SecretMaterial executionSecrets(UUID account, String operation) {
    if (ExecutionContexts.require().actor() != ExecutionContext.Actor.SERVICE)
      throw new AccessDeniedException("Platform service grant required");
    return providers.platform(
        Permissions.Platform.PROVIDER_SECRET_EXECUTE,
        true,
        () -> {
          repository.authorizeExecution(account, operation);
          Map<String, String> values = new HashMap<>();
          for (var row : repository.ciphertexts(account, true))
            values.put(
                row.credentialKey(),
                crypto.decrypt(
                    row.ciphertext(), row.keyVersion(), aad(account, row.credentialKey())));
          repository.authorizeExecution(account, operation);
          audit.recordAction(account, "PROVIDER_SECRETS_USED");
          return new SecretMaterial(values);
        });
  }

  static final class SecretMaterial implements AutoCloseable {
    private final Map<String, String> values;

    SecretMaterial(Map<String, String> values) {
      this.values = values;
    }

    Map<String, String> credentials() {
      return java.util.Collections.unmodifiableMap(values);
    }

    @Override
    public void close() {
      values.clear();
    }

    @Override
    public String toString() {
      return "SecretMaterial[REDACTED]";
    }
  }

  private static String aad(UUID account, String name) {
    var s = DataScope.platform();
    return s.id() + "/" + s.environment().name() + "/" + account + "/" + name;
  }

  private static void name(String name) {
    if (name == null || !name.matches("[a-z][a-z0-9_]{0,79}"))
      throw BusinessException.validationError("Invalid secret name");
  }

  private static void changed(boolean changed) {
    if (!changed) throw BusinessException.validationError("Secret unavailable or version changed");
  }
}
