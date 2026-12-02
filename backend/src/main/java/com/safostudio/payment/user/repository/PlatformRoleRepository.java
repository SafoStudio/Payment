package com.safostudio.payment.user.repository;

import com.safostudio.payment.user.domain.PlatformRole;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
@RequiredArgsConstructor
public class PlatformRoleRepository {
  private final JdbcTemplate jdbc;

  public List<PlatformRole> findByUserId(UUID id) {
    return jdbc.query(
        "SELECT role FROM platform_user_roles WHERE user_id = ? ORDER BY role",
        (rs, row) -> PlatformRole.valueOf(rs.getString("role")),
        id);
  }

  public Map<UUID, List<PlatformRole>> findByUserIds(Collection<UUID> ids) {
    if (ids.isEmpty()) return Map.of();
    record Assignment(UUID userId, PlatformRole role) {}
    return new NamedParameterJdbcTemplate(jdbc)
            .query(
                "SELECT user_id, role FROM platform_user_roles WHERE user_id IN (:ids) ORDER BY user_id, role",
                Map.of("ids", ids),
                (rs, row) ->
                    new Assignment(
                        rs.getObject("user_id", UUID.class),
                        PlatformRole.valueOf(rs.getString("role"))))
            .stream()
            .collect(
                Collectors.groupingBy(
                    Assignment::userId, Collectors.mapping(Assignment::role, Collectors.toList())));
  }
}
