package com.safostudio.payment.wallet.api;

import com.safostudio.payment.wallet.dto.CreateWalletRequest;
import com.safostudio.payment.wallet.dto.WalletResponse;
import com.safostudio.payment.wallet.service.WalletService;
import java.util.List;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.graphql.data.method.annotation.Argument;
import org.springframework.graphql.data.method.annotation.MutationMapping;
import org.springframework.graphql.data.method.annotation.QueryMapping;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.stereotype.Controller;

@Controller
@RequiredArgsConstructor
public class WalletController {

  private final WalletService walletService;

  @PreAuthorize("denyAll()")
  @QueryMapping
  public WalletResponse wallet(@Argument UUID id) {
    return walletService.getWallet(id);
  }

  @PreAuthorize("denyAll()")
  @QueryMapping
  public List<WalletResponse> walletsByUserId(@Argument UUID userId) {
    return walletService.getWalletsByUserId(userId);
  }

  @PreAuthorize("denyAll()")
  @QueryMapping
  public List<WalletResponse> wallets() {
    return walletService.getAllWallets();
  }

  @PreAuthorize("denyAll()")
  @MutationMapping
  public WalletResponse createWallet(@Argument CreateWalletRequest input) {
    return walletService.createWallet(input);
  }

  @PreAuthorize("denyAll()")
  @MutationMapping
  public WalletResponse blockWallet(@Argument UUID id) {
    return walletService.blockWallet(id);
  }

  @PreAuthorize("denyAll()")
  @MutationMapping
  public WalletResponse unblockWallet(@Argument UUID id) {
    return walletService.unblockWallet(id);
  }

  @PreAuthorize("denyAll()")
  @MutationMapping
  public WalletResponse closeWallet(@Argument UUID id) {
    return walletService.closeWallet(id);
  }
}
