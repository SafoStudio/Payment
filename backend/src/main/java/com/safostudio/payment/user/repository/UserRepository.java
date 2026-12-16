package com.safostudio.payment.user.repository;

import com.safostudio.payment.user.domain.User;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jdbc.repository.query.Query;
import org.springframework.data.repository.Repository;
import org.springframework.data.repository.query.Param;

public interface UserRepository extends Repository<User, UUID> {
  Optional<User> findById(UUID id);

  @Query(
      """
      INSERT INTO users(email,first_name,last_name,phone)
      VALUES (:email,:firstName,:lastName,:phone) RETURNING *
      """)
  User createProfile(String email, String firstName, String lastName, String phone);

  @Query(
      """
      UPDATE users SET first_name=:firstName,last_name=:lastName,phone=:phone,updated_at=clock_timestamp()
      WHERE id=:id RETURNING *
      """)
  User updateProfile(UUID id, String firstName, String lastName, String phone);

  @Query("SELECT * FROM manage_user_status(:id,:status)")
  User changeStatus(UUID id, String status);

  @Query("SELECT invalidate_own_sessions()")
  long invalidateOwnSessions();

  @Query("SELECT * FROM auth_find_user(:email)")
  Optional<User> findByEmail(@Param("email") String email);

  @Query("SELECT EXISTS(SELECT 1 FROM auth_find_user(:email))")
  boolean existsByEmail(@Param("email") String email);

  @Query("SELECT auth_phone_exists(:phone)")
  boolean existsByPhone(@Param("phone") String phone);

  @Query("SELECT * FROM register_identity(:email,:firstName,:lastName,:passwordHash)")
  User register(
      @Param("email") String email,
      @Param("firstName") String firstName,
      @Param("lastName") String lastName,
      @Param("passwordHash") String passwordHash);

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
