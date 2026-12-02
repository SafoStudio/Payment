package com.safostudio.payment.user.service;

import com.safostudio.payment.organization.service.MemberIdentityDirectory;
import java.util.Collection;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;

@Service
@RequiredArgsConstructor
public class UserMemberIdentityDirectory implements MemberIdentityDirectory {
  private final JdbcTemplate jdbc;

  public Identity requireActive(UUID id) {
    var identity = findByIds(java.util.List.of(id)).get(id);
    if (identity == null || !identity.active())
      throw new AccessDeniedException("Identity unavailable");
    return identity;
  }

  public Map<UUID, Identity> findByIds(Collection<UUID> ids) {
    if (ids.isEmpty()) return Map.of();
    return jdbc
        .query(
            "SELECT * FROM member_identity(?)",
            statement ->
                statement.setArray(
                    1, statement.getConnection().createArrayOf("uuid", ids.toArray())),
            (r, n) ->
                new Identity(
                    r.getObject("id", UUID.class),
                    r.getString("email"),
                    r.getString("full_name"),
                    r.getBoolean("active"),
                    r.getBoolean("email_verified"),
                    r.getLong("auth_version")))
        .stream()
        .collect(Collectors.toMap(Identity::id, i -> i));
  }
}
