package com.safostudio.payment.provider.repository;

import com.safostudio.payment.shared.security.DataScope;
import java.util.List;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.jspecify.annotations.NonNull;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Repository
@RequiredArgsConstructor
@Transactional(propagation = Propagation.MANDATORY)
public class ProviderSecretRepository {
  private final JdbcTemplate jdbc;

  public record Metadata(String credentialKey, int keyVersion, long version, boolean revoked) {}

  public record Ciphertext(String credentialKey, String ciphertext, int keyVersion, long version) {
    @Override
    public @NonNull String toString() {
      return "Ciphertext[REDACTED]";
    }
  }

  public List<Metadata> metadata(UUID account) {
    DataScope.platform();
    return jdbc.query(
        "SELECT * FROM provider_secret_metadata(?)",
        (r, n) -> new Metadata(r.getString(1), r.getInt(2), r.getLong(3), r.getBoolean(4)),
        account);
  }

  public List<Ciphertext> ciphertexts(UUID account, boolean execution) {
    DataScope.platform();
    return jdbc.query(
        "SELECT * FROM provider_secret_ciphertexts(?,?)",
        (r, n) -> new Ciphertext(r.getString(1), r.getString(2), r.getInt(3), r.getLong(4)),
        account,
        execution);
  }

  public void authorizeExecution(UUID account, String operation) {
    DataScope.platform();
    jdbc.queryForObject("SELECT provider_execute_authorize(?,?)", Object.class, account, operation);
  }

  public boolean write(
      UUID account, String name, String ciphertext, int keyVersion, long expected, boolean revoke) {
    DataScope.platform();
    return Boolean.TRUE.equals(
        jdbc.queryForObject(
            "SELECT write_provider_secret(?,?,?,?,?,?)",
            Boolean.class,
            account,
            name,
            ciphertext,
            keyVersion,
            expected,
            revoke));
  }
}
