package com.safostudio.payment.user.auth.api;

import com.safostudio.payment.shared.security.AppUserDetails;
import com.safostudio.payment.user.auth.RecentAuthentication;
import com.safostudio.payment.user.auth.dto.PasskeyDeleteResponse;
import com.safostudio.payment.user.auth.dto.PasskeyListResponse;
import com.safostudio.payment.user.auth.dto.PasskeyView;
import com.safostudio.payment.user.auth.service.PasskeyRevocationService;
import com.safostudio.payment.user.domain.User;
import com.safostudio.payment.user.repository.UserRepository;
import java.util.Base64;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.security.web.webauthn.api.Bytes;
import org.springframework.security.web.webauthn.api.CredentialRecord;
import org.springframework.security.web.webauthn.api.PublicKeyCredentialUserEntity;
import org.springframework.security.web.webauthn.management.PublicKeyCredentialUserEntityRepository;
import org.springframework.security.web.webauthn.management.UserCredentialRepository;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/webauthn/credentials")
@RequiredArgsConstructor
public class PasskeyCredentialsController {

  private static final String NOT_AUTHENTICATED = "Not authenticated";
  private static final String USER_NOT_FOUND = "User not found";
  private static final String CREDENTIAL_NOT_FOUND = "Credential not found";
  private static final String LAST_AUTH_METHOD =
      "Add another passkey or set a password through account recovery before removing this passkey";
  private static final String INVALID_CREDENTIAL_ID = "Invalid credential id";

  private final UserRepository userRepository;
  private final PublicKeyCredentialUserEntityRepository userEntities;
  private final UserCredentialRepository userCredentials;
  private final PasskeyRevocationService revocation;

  @GetMapping
  @Transactional(readOnly = true)
  public ResponseEntity<PasskeyListResponse> list(Authentication authentication) {
    if (authentication == null || !authentication.isAuthenticated()) {
      return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
          .body(PasskeyListResponse.error(NOT_AUTHENTICATED));
    }

    User user = userRepository.findByEmail(authentication.getName()).orElse(null);
    if (user == null) {
      return ResponseEntity.status(HttpStatus.NOT_FOUND)
          .body(PasskeyListResponse.error(USER_NOT_FOUND));
    }

    PublicKeyCredentialUserEntity userEntity = userEntities.findByUsername(user.getEmail());
    if (userEntity == null) {
      return ResponseEntity.ok(PasskeyListResponse.ok(List.of()));
    }

    List<PasskeyView> items =
        userCredentials.findByUserId(userEntity.getId()).stream().map(this::toView).toList();

    return ResponseEntity.ok(PasskeyListResponse.ok(items));
  }

  @DeleteMapping("/{credentialId}")
  public ResponseEntity<PasskeyDeleteResponse> delete(
      @PathVariable String credentialId, Authentication authentication) {
    if (authentication == null || !(authentication.getPrincipal() instanceof AppUserDetails)) {
      return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
          .body(PasskeyDeleteResponse.error(NOT_AUTHENTICATED));
    }

    Bytes credentialBytes = decode(credentialId);
    if (credentialBytes == null) {
      return ResponseEntity.badRequest().body(PasskeyDeleteResponse.error(INVALID_CREDENTIAL_ID));
    }

    return switch (revocation.revoke(credentialBytes)) {
      case REVOKED -> ResponseEntity.ok(PasskeyDeleteResponse.ok());
      case SESSION_EXPIRED ->
          ResponseEntity.status(HttpStatus.UNAUTHORIZED)
              .body(PasskeyDeleteResponse.error(NOT_AUTHENTICATED));
      case RECENT_AUTH_REQUIRED ->
          ResponseEntity.status(HttpStatus.FORBIDDEN)
              .header(RecentAuthentication.REQUIRED_HEADER, "1")
              .header("Cache-Control", "no-store")
              .body(PasskeyDeleteResponse.error("Sign in again to manage passkeys"));
      case MISSING ->
          ResponseEntity.status(HttpStatus.NOT_FOUND)
              .body(PasskeyDeleteResponse.error(CREDENTIAL_NOT_FOUND));
      case LAST_METHOD ->
          ResponseEntity.badRequest().body(PasskeyDeleteResponse.error(LAST_AUTH_METHOD));
    };
  }

  private PasskeyView toView(CredentialRecord credential) {
    credential.getLabel();
    return new PasskeyView(
        Base64.getUrlEncoder()
            .withoutPadding()
            .encodeToString(credential.getCredentialId().getBytes()),
        credential.getLabel(),
        credential.getCreated(),
        credential.getLastUsed());
  }

  private Bytes decode(String credentialId) {
    try {
      return new Bytes(Base64.getUrlDecoder().decode(credentialId));
    } catch (IllegalArgumentException e) {
      return null;
    }
  }
}
