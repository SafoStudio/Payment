package com.safostudio.payment.payment.domain;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

/** Persisted intent metadata. PSP execution and accounting transitions are introduced later. */
public record Payment(
    UUID id,
    UUID organizationId,
    String environment,
    UUID merchantProviderAccountId,
    UUID platformEntityId,
    UUID providerAccountId,
    BigDecimal amount,
    String currency,
    String status,
    long version,
    Instant createdAt) {}
