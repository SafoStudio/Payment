package com.safostudio.payment.shared.config;

import com.safostudio.payment.shared.exception.BusinessException;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

@Getter
@Setter
@Component
@ConfigurationProperties(prefix = "payment.system")
public class SystemWalletsProperties {

  private UUID customerWalletId;
  private UUID feeWalletId;
  private Map<String, UUID> customerWallets = Map.of();
  private Map<String, UUID> feeWallets = Map.of();

  public UUID customerWalletId(String currency) {
    return walletId(customerWallets, customerWalletId, currency, "Customer");
  }

  public UUID feeWalletId(String currency) {
    return walletId(feeWallets, feeWalletId, currency, "Fee");
  }

  private UUID walletId(
      Map<String, UUID> wallets, UUID legacyUsdId, String currency, String purpose) {
    UUID id = currency == null ? null : wallets.get(currency);
    if (id == null && currency != null) {
      id = wallets.get(currency.toLowerCase(Locale.ROOT));
    }
    if (id == null && "USD".equals(currency)) {
      id = legacyUsdId;
    }
    if (id == null) {
      throw BusinessException.validationError(
          purpose + " system wallet is not configured for " + currency);
    }
    return id;
  }
}
