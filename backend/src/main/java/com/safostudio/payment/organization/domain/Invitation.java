package com.safostudio.payment.organization.domain;

import java.time.Instant;
import java.util.UUID;

public record Invitation(
    UUID id,
    UUID organizationId,
    String email,
    OrganizationRole role,
    InvitationStatus status,
    UUID invitedBy,
    Instant expiresAt,
    Instant createdAt) {}
