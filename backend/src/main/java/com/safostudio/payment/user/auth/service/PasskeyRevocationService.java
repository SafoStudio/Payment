package com.safostudio.payment.user.auth.service;

import com.safostudio.payment.organization.service.OrganizationAuthorization;
import com.safostudio.payment.shared.security.ExecutionContext;
import com.safostudio.payment.shared.security.ExecutionTransactions;
import com.safostudio.payment.user.auth.RecentAuthentication;
import com.safostudio.payment.user.repository.UserRepository;
import java.time.Instant;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.security.web.webauthn.api.Bytes;
import org.springframework.security.web.webauthn.management.PublicKeyCredentialUserEntityRepository;
import org.springframework.security.web.webauthn.management.UserCredentialRepository;
import org.springframework.stereotype.Service;

@Service
@RequiredArgsConstructor
public class PasskeyRevocationService {
  public enum Result {
    REVOKED,
    SESSION_EXPIRED,
    RECENT_AUTH_REQUIRED,
    MISSING,
    LAST_METHOD
  }

  private final OrganizationAuthorization authorization;
  private final ExecutionTransactions transactions;
  private final UserRepository users;
  private final PublicKeyCredentialUserEntityRepository userEntities;
  private final UserCredentialRepository credentials;

  public Result revoke(Bytes credentialId) {
    var context =
        authorization.resolve(
            null, ExecutionContext.Environment.SANDBOX, false, UUID.randomUUID().toString());
    return transactions.write(context, () -> revokeLocked(context, credentialId));
  }

  private Result revokeLocked(ExecutionContext context, Bytes credentialId) {
    // A password reset and two concurrent removals must see the same serialized user state.
    var user = users.findByIdForUpdate(context.actorId()).orElse(null);
    if (user == null
        || !user.isActive()
        || user.getAuthVersion() != context.authenticationVersion()) return Result.SESSION_EXPIRED;
    var now = Instant.now();
    if (!RecentAuthentication.isRecent(context.authenticatedAt(), now))
      return Result.RECENT_AUTH_REQUIRED;
    var entity = userEntities.findByUsername(user.getEmail());
    if (entity == null) return Result.MISSING;
    var owned = credentials.findByUserId(entity.getId());
    if (owned.stream().noneMatch(credential -> credentialId.equals(credential.getCredentialId())))
      return Result.MISSING;
    if (owned.size() == 1 && (user.getPasswordHash() == null || user.getPasswordHash().isBlank()))
      return Result.LAST_METHOD;

    credentials.delete(credentialId);
    user.setAuthVersion(user.getAuthVersion() + 1);
    user.setUpdatedAt(now);
    users.save(user);
    return Result.REVOKED;
  }
}
