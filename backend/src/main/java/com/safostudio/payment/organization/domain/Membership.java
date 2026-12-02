package com.safostudio.payment.organization.domain;

import java.time.Instant;
import java.util.UUID;

public record Membership(
    UUID id,
    UUID organizationId,
    UUID userId,
    OrganizationRole role,
    MembershipStatus status,
    long version,
    Instant createdAt,
    Instant updatedAt) {}
