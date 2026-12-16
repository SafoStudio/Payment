package com.safostudio.payment.user.auth.service;

import com.safostudio.payment.shared.exception.BusinessException;
import com.safostudio.payment.shared.exception.ErrorCode;
import com.safostudio.payment.shared.security.SecureTokens;
import com.safostudio.payment.user.service.UserService;
import java.sql.Timestamp;
import java.time.Clock;
import java.util.Optional;
import lombok.RequiredArgsConstructor;
import org.jspecify.annotations.NullMarked;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
@NullMarked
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
  private final PasswordEncoder passwords;
  private final Clock clock;

  @Transactional
  public Optional<Dispatch> issue(String email, Purpose purpose) {
    String canonical = UserService.canonicalEmail(email);
    String token = SecureTokens.create();
    boolean issued =
        Boolean.TRUE.equals(
            jdbc.queryForObject(
                "SELECT issue_identity_token(?,?,?,?)",
                Boolean.class,
                canonical,
                purpose.name(),
                SecureTokens.hash(token),
                Timestamp.from(
                    clock.instant().plusSeconds(purpose == Purpose.VERIFY_EMAIL ? 1800 : 900))));
    return issued ? Optional.of(new Dispatch(canonical, purpose, token)) : Optional.empty();
  }

  @Transactional
  public void verify(String token) {
    consume(tokenHash(token), Purpose.VERIFY_EMAIL, null);
  }

  @Transactional
  public void reset(String token, String password) {
    String hash = tokenHash(token);
    RegistrationService.validatePassword(password);
    consume(hash, Purpose.RESET_PASSWORD, passwords.encode(password));
  }

  private static String tokenHash(String token) {
    if (token == null || !token.matches("[A-Za-z0-9_-]{43}")) throw invalidToken();
    return SecureTokens.hash(token);
  }

  private void consume(
      String hash, Purpose purpose, @org.jspecify.annotations.Nullable String passwordHash) {
    if (!Boolean.TRUE.equals(
        jdbc.queryForObject(
            "SELECT consume_identity_token(?,?,?::text)",
            Boolean.class,
            hash,
            purpose.name(),
            passwordHash))) throw invalidToken();
  }

  private static BusinessException invalidToken() {
    return new BusinessException(ErrorCode.INVALID_IDENTITY_TOKEN, "Link is invalid or expired");
  }
}
