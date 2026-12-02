package com.safostudio.payment.user.auth.service;

import com.safostudio.payment.shared.exception.BusinessException;
import com.safostudio.payment.shared.exception.ErrorCode;
import com.safostudio.payment.shared.security.SecureTokens;
import com.safostudio.payment.user.domain.User;
import com.safostudio.payment.user.repository.UserRepository;
import com.safostudio.payment.user.service.UserService;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
public class IdentityTokenService {
  public enum Purpose {
    VERIFY_EMAIL,
    RESET_PASSWORD
  }

  public record Dispatch(String email, Purpose purpose, String token) {
    @Override
    public String toString() {
      return "IdentityDispatch[purpose=" + purpose + ", token=REDACTED]";
    }
  }

  private final JdbcTemplate jdbc;
  private final UserRepository users;
  private final PasswordEncoder passwords;

  @Transactional
  public Optional<Dispatch> issue(String email, Purpose purpose) {
    var initial = users.findByEmail(UserService.canonicalEmail(email));
    if (initial.isEmpty()) return Optional.empty();
    var user = users.findByIdForUpdate(initial.get().getId()).orElseThrow();
    if (!user.isActive() || (purpose == Purpose.VERIFY_EMAIL && user.getEmailVerifiedAt() != null))
      return Optional.empty();
    jdbc.update(
        "UPDATE identity_tokens SET revoked_at=now() WHERE user_id=? AND purpose=? AND consumed_at IS NULL AND revoked_at IS NULL",
        user.getId(),
        purpose.name());
    String token = SecureTokens.create();
    jdbc.update(
        "INSERT INTO identity_tokens(id,user_id,purpose,token_hash,expires_at) VALUES (?,?,?,?,?)",
        UUID.randomUUID(),
        user.getId(),
        purpose.name(),
        SecureTokens.hash(token),
        Timestamp.from(Instant.now().plusSeconds(purpose == Purpose.VERIFY_EMAIL ? 1800 : 900)));
    return Optional.of(new Dispatch(user.getEmail(), purpose, token));
  }

  @Transactional
  public void verify(String token) {
    User user = consume(token, Purpose.VERIFY_EMAIL);
    user.setEmailVerifiedAt(Instant.now());
    user.setUpdatedAt(Instant.now());
    users.save(user);
  }

  @Transactional
  public void reset(String token, String password) {
    RegistrationService.validatePassword(password);
    User user = consume(token, Purpose.RESET_PASSWORD);
    user.setPasswordHash(passwords.encode(password));
    user.setAuthVersion(user.getAuthVersion() + 1);
    user.setEmailVerifiedAt(Instant.now());
    user.setUpdatedAt(Instant.now());
    users.save(user);
    jdbc.update(
        "UPDATE identity_tokens SET revoked_at=now() WHERE user_id=? AND consumed_at IS NULL AND revoked_at IS NULL",
        user.getId());
  }

  private User consume(String token, Purpose purpose) {
    if (token == null || !token.matches("[A-Za-z0-9_-]{43}")) throw invalid();
    String hash = SecureTokens.hash(token);
    var ids =
        jdbc.query(
            "SELECT user_id FROM identity_tokens WHERE token_hash=? AND purpose=?",
            (r, n) -> r.getObject(1, UUID.class),
            hash,
            purpose.name());
    if (ids.isEmpty()) throw invalid();
    User user =
        users
            .findByIdForUpdate(ids.getFirst())
            .filter(User::isActive)
            .orElseThrow(IdentityTokenService::invalid);
    if (jdbc.update(
            "UPDATE identity_tokens SET consumed_at=now() WHERE token_hash=? AND purpose=? AND consumed_at IS NULL AND revoked_at IS NULL AND expires_at>now()",
            hash,
            purpose.name())
        != 1) throw invalid();
    return user;
  }

  private static BusinessException invalid() {
    return new BusinessException(ErrorCode.INVALID_IDENTITY_TOKEN, "Link is invalid or expired");
  }
}
