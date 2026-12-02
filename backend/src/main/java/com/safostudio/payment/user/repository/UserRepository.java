package com.safostudio.payment.user.repository;

import com.safostudio.payment.user.domain.User;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jdbc.repository.query.Query;
import org.springframework.data.repository.CrudRepository;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

@Repository
public interface UserRepository extends CrudRepository<User, UUID> {

  Optional<User> findByEmail(String email);

  boolean existsByEmail(String email);

  boolean existsByPhone(String phone);

  @Query("SELECT * FROM users WHERE status = 'ACTIVE'")
  List<User> findAllActive();

  @Query(
      """
          SELECT u.* FROM users u
          JOIN platform_user_roles r ON r.user_id = u.id
          WHERE r.role = :roleCode
          """)
  List<User> findAllByRoleCode(@Param("roleCode") String roleCode);

  @Query(
      """
      SELECT u.* FROM users u
      WHERE (:status::text IS NULL OR u.status = :status::text)
        AND (:roleCode::text IS NULL OR EXISTS (SELECT 1 FROM platform_user_roles r WHERE r.user_id = u.id AND r.role = :roleCode::text))
        AND (
          :cursorTime::timestamptz IS NULL
          OR (u.created_at, u.id) < (:cursorTime::timestamptz, :cursorId::uuid)
        )
      ORDER BY u.created_at DESC, u.id DESC
      LIMIT :limit
      """)
  List<User> findPage(
      @Param("status") String status,
      @Param("roleCode") String roleCode,
      @Param("cursorTime") Instant cursorTime,
      @Param("cursorId") UUID cursorId,
      @Param("limit") int limit);

  @Query("SELECT * FROM users WHERE id = :id FOR UPDATE")
  Optional<User> findByIdForUpdate(@Param("id") UUID id);
}
