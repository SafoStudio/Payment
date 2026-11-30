package com.safostudio.payment.user.service;

import com.safostudio.payment.shared.exception.BusinessException;
import com.safostudio.payment.user.repository.UserRepository;
import com.safostudio.payment.wallet.service.WalletOwnerDirectory;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.UUID;

@Component
@RequiredArgsConstructor
public class UserWalletOwnerDirectory implements WalletOwnerDirectory {

  private final UserRepository users;

  @Override
  public boolean exists(UUID userId) {
    return users.existsById(userId);
  }

  @Override
  public void requireActive(UUID userId) {
    var user = users.findById(userId)
            .orElseThrow(() -> BusinessException.userNotFound(userId));
    if (!user.isActive()) {
      throw BusinessException.userNotActive(userId, user.getStatus());
    }
  }
}
