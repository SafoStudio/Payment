package com.safostudio.payment.user.auth.dto;

public record PasskeyEnrollmentResponse(String email, boolean enrolled, int credentialsCount) {}
