package com.safostudio.payment.organization.service;

public interface InvitationDelivery {
  void deliver(String email, String organizationName, String token);
}
