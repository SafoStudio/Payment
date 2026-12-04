package com.safostudio.payment.merchant.repository;

import com.safostudio.payment.merchant.domain.ApiKeyToken;
import com.safostudio.payment.shared.security.DataScope;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Repository
@RequiredArgsConstructor
@Transactional(propagation = Propagation.MANDATORY)
public class ApiKeyRepository {
  private final JdbcTemplate jdbc;

  public record Metadata(
      UUID id,
      String label,
      String prefix,
      List<String> scopes,
      String createdAt,
      String expiresAt,
      String revokedAt,
      String lastUsedAt,
      long version,
      UUID replacedBy) {}

  public record Identity(
      UUID id, UUID organizationId, String environment, List<String> scopes, long version) {}

  public List<Metadata> page(DataScope.Cursor after) {
    var scope = DataScope.tenant();
    if (after != null) after.require("merchant-api-keys");
    return jdbc.query(
        "SELECT * FROM merchant_api_key_metadata WHERE organization_id=? AND environment=? AND (?::timestamptz IS NULL OR (created_at,id)<(?::timestamptz,?::uuid)) ORDER BY created_at DESC,id DESC LIMIT 51",
        this::mapMetadata,
        scope.id(),
        scope.environment().name(),
        after == null ? null : Timestamp.from(after.createdAt()),
        after == null ? null : Timestamp.from(after.createdAt()),
        after == null ? null : after.id());
  }

  public Metadata metadata(UUID id) {
    return jdbc.queryForObject(
        "SELECT * FROM merchant_api_key_metadata WHERE id=?", this::mapMetadata, id);
  }

  public void issue(ApiKeyToken token, String label, List<String> scopes, Instant expires) {
    jdbc.queryForObject(
        "SELECT merchant_api_key_issue(?,?,?,?,?::text[],?)",
        UUID.class,
        token.id(),
        label,
        token.prefix(),
        token.hash(),
        "{" + String.join(",", scopes) + "}",
        Timestamp.from(expires));
  }

  public void rotate(UUID previous, ApiKeyToken token, Instant expires) {
    jdbc.queryForObject(
        "SELECT merchant_api_key_rotate(?,?,?,?,?)",
        UUID.class,
        previous,
        token.id(),
        token.prefix(),
        token.hash(),
        Timestamp.from(expires));
  }

  public boolean revoke(UUID id) {
    return Boolean.TRUE.equals(
        jdbc.queryForObject("SELECT merchant_api_key_revoke(?)", Boolean.class, id));
  }

  public Optional<Identity> authenticate(ApiKeyToken token, String requestId) {
    return jdbc
        .query(
            "SELECT * FROM merchant_api_key_authenticate(?,?,?)",
            (r, n) ->
                new Identity(
                    r.getObject("id", UUID.class),
                    r.getObject("organization_id", UUID.class),
                    r.getString("environment"),
                    scopes(r),
                    r.getLong("version")),
            token.id(),
            token.hash(),
            requestId)
        .stream()
        .findFirst();
  }

  private Metadata mapMetadata(ResultSet r, int index) throws SQLException {
    return new Metadata(
        r.getObject("id", UUID.class),
        r.getString("label"),
        r.getString("public_prefix"),
        scopes(r),
        instant(r, "created_at"),
        instant(r, "expires_at"),
        instant(r, "revoked_at"),
        instant(r, "last_used_at"),
        r.getLong("version"),
        r.getObject("replaced_by", UUID.class));
  }

  private static List<String> scopes(ResultSet r) throws SQLException {
    var array = r.getArray("scopes");
    try {
      return List.of((String[]) array.getArray());
    } finally {
      array.free();
    }
  }

  private static String instant(ResultSet r, String name) throws SQLException {
    var value = r.getTimestamp(name);
    return value == null ? null : value.toInstant().toString();
  }
}
