package com.safostudio.payment.user.service;

import com.safostudio.payment.organization.service.MemberIdentityDirectory;
import com.safostudio.payment.user.domain.User;
import com.safostudio.payment.user.repository.UserRepository;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.StreamSupport;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;

@Service
@RequiredArgsConstructor
public class UserMemberIdentityDirectory implements MemberIdentityDirectory {
  private final UserRepository users;

  public Identity requireActive(UUID id) {
    return users
        .findById(id)
        .filter(User::isActive)
        .map(this::identity)
        .orElseThrow(() -> new AccessDeniedException("Identity unavailable"));
  }

  public Map<UUID, Identity> findByIds(java.util.Collection<UUID> ids) {
    return StreamSupport.stream(users.findAllById(ids).spliterator(), false)
        .map(this::identity)
        .collect(Collectors.toMap(Identity::id, i -> i));
  }

  private Identity identity(User u) {
    return new Identity(
        u.getId(),
        u.getEmail(),
        u.getFirstName() + " " + u.getLastName(),
        u.isActive(),
        u.getEmailVerifiedAt() != null,
        u.getAuthVersion());
  }
}
