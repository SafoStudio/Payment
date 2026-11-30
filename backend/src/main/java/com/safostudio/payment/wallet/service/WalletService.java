package com.safostudio.payment.wallet.service;

import com.safostudio.payment.shared.exception.BusinessException;
import com.safostudio.payment.shared.security.AppUserDetails;
import com.safostudio.payment.shared.util.MoneyUtils;
import com.safostudio.payment.wallet.domain.Wallet;
import com.safostudio.payment.wallet.domain.WalletStatus;
import com.safostudio.payment.wallet.repository.WalletRepository;
import com.safostudio.payment.wallet.dto.CreateWalletRequest;
import com.safostudio.payment.wallet.dto.WalletResponse;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

@Slf4j
@Service
@RequiredArgsConstructor
public class WalletService {

  private static final String ADMIN_ROLE = "ROLE_ADMIN";

  private final WalletRepository walletRepository;
  private final WalletOwnerDirectory owners;

  @Transactional
  public WalletResponse createWallet(CreateWalletRequest request) {
    MoneyUtils.validateCurrency(request.getCurrency());

    if (!currentUserIsAdmin()) {
      UUID currentUserId = currentUserIdOrNull();
      if (currentUserId == null || !currentUserId.equals(request.getUserId())) {
        throw BusinessException.validationError("Cannot create a wallet for another user");
      }
    }

    owners.requireActive(request.getUserId());

    if (walletRepository.existsByUserIdAndCurrency(request.getUserId(), request.getCurrency())) {
      throw BusinessException.walletAlreadyExists(request.getUserId(), request.getCurrency());
    }

    Wallet wallet = Wallet.builder()
            .userId(request.getUserId())
            .balance(BigDecimal.ZERO)
            .currency(request.getCurrency())
            .status(WalletStatus.ACTIVE)
            .createdAt(Instant.now())
            .updatedAt(Instant.now())
            .build();

    Wallet saved = walletRepository.save(wallet);
    return WalletResponse.fromDomain(saved);
  }

  @Transactional(readOnly = true)
  public WalletResponse getWallet(UUID walletId) {
    Wallet wallet = findWalletById(walletId);
    return WalletResponse.fromDomain(wallet);
  }

  @Transactional(readOnly = true)
  public List<WalletResponse> getWalletsByUserId(UUID userId) {
    if (!owners.exists(userId)) {
      throw BusinessException.userNotFound(userId);
    }

    return walletRepository.findAllByUserId(userId).stream()
            .map(WalletResponse::fromDomain)
            .toList();
  }

  @Transactional
  public WalletResponse blockWallet(UUID walletId) {
    Wallet wallet = findWalletById(walletId);

    validateUserForWallet(wallet.getUserId());

    wallet.block();

    Wallet saved = walletRepository.save(wallet);

    return WalletResponse.fromDomain(saved);
  }

  @Transactional
  public WalletResponse unblockWallet(UUID walletId) {
    Wallet wallet = findWalletById(walletId);

    validateUserForWallet(wallet.getUserId());

    wallet.unblock();

    Wallet saved = walletRepository.save(wallet);

    return WalletResponse.fromDomain(saved);
  }

  @Transactional
  public WalletResponse closeWallet(UUID walletId) {
    Wallet wallet = findWalletById(walletId);

    validateUserForWallet(wallet.getUserId());

    wallet.close();

    Wallet saved = walletRepository.save(wallet);

    return WalletResponse.fromDomain(saved);
  }

  @Transactional(readOnly = true)
  public List<WalletResponse> getAllWallets() {
    return walletRepository.findAllUserWallets().stream()
            .map(WalletResponse::fromDomain)
            .toList();
  }

  private Wallet findWalletById(UUID walletId) {
    return walletRepository.findById(walletId)
            .orElseThrow(() -> BusinessException.walletNotFound(walletId));
  }

  @Transactional(readOnly = true)
  public boolean hasWallets(UUID userId) {
    return walletRepository.existsByUserId(userId);
  }

  @Transactional(readOnly = true)
  public List<Wallet> findForOwners(Set<UUID> userIds) {
    return userIds.isEmpty() ? List.of() : walletRepository.findAllByUserIdIn(userIds);
  }

  @Transactional(readOnly = true)
  public boolean walletExists(UUID walletId) {
    return walletRepository.existsById(walletId);
  }

  @Transactional(readOnly = true)
  public Optional<Wallet> findWallet(UUID walletId) {
    return walletRepository.findById(walletId);
  }

  @Transactional(propagation = Propagation.MANDATORY)
  public void saveBalance(Wallet wallet) {
    walletRepository.save(wallet);
  }

  private void validateUserForWallet(UUID userId) {
    if (userId == null) {
      log.debug("Skipping user validation for system wallet (userId is null)");
      return;
    }

    owners.requireActive(userId);
  }

  private boolean currentUserIsAdmin() {
    Authentication auth = SecurityContextHolder.getContext().getAuthentication();
    if (auth == null) return false;
    for (GrantedAuthority a : auth.getAuthorities()) {
      if (ADMIN_ROLE.equals(a.getAuthority())) return true;
    }
    return false;
  }

  private UUID currentUserIdOrNull() {
    Authentication auth = SecurityContextHolder.getContext().getAuthentication();
    if (auth == null || !(auth.getPrincipal() instanceof AppUserDetails principal)) {
      return null;
    }
    return principal.getUserId();
  }
}
