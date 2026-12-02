package com.safostudio.payment.organization.service;

import java.util.Collection;
import java.util.Map;
import java.util.UUID;

/** Organization owns this port; the identity module supplies safe identity metadata. */
public interface MemberIdentityDirectory {
  record Identity(
      UUID id,
      String email,
      String fullName,
      boolean active,
      boolean emailVerified,
      long authVersion) {}

  Identity requireActive(UUID userId);

  Map<UUID, Identity> findByIds(Collection<UUID> ids);
}
