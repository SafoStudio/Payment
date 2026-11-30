package com.safostudio.payment.wallet.service;

import java.util.UUID;

public interface WalletOwnerDirectory {

  boolean exists(UUID userId);

  void requireActive(UUID userId);
}
