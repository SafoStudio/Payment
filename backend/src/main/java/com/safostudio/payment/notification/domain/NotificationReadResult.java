package com.safostudio.payment.notification.domain;

import java.time.Instant;

public record NotificationReadResult(boolean found, Instant readAt) {}
