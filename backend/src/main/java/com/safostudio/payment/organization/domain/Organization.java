package com.safostudio.payment.organization.domain;

import java.time.Instant;
import java.util.UUID;

public record Organization(
    UUID id,
    String name,
    OrganizationStatus status,
    long version,
    Instant createdAt,
    Instant updatedAt) {}
