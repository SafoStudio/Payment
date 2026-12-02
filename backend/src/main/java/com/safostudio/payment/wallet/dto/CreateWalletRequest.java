package com.safostudio.payment.wallet.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import java.util.UUID;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class CreateWalletRequest {

  @NotNull(message = "User ID is required")
  private UUID userId;

  @NotBlank(message = "Currency is required")
  @Pattern(
      regexp = "^[A-Z]{3}$",
      message = "Currency must be a valid ISO 4217 code (e.g., USD, EUR)")
  private String currency;
}
