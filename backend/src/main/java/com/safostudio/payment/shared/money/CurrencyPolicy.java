package com.safostudio.payment.shared.money;

import com.safostudio.payment.shared.exception.BusinessException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.Currency;
import java.util.regex.Pattern;

/** Internal storage is NUMERIC(19,4); command amounts use the currency's minor unit. */
public final class CurrencyPolicy {
  public static final BigDecimal MAX_AMOUNT = new BigDecimal("999999999999999.9999");
  public static final RoundingMode FEE_ROUNDING = RoundingMode.HALF_UP;

  /**
   * Strict ASCII decimal: 1–15 integer digits, optional '.' followed by 1–4 fraction digits.
   * {@code (?-U)} disables Unicode character classes so {@code \d} can never match non-ASCII
   * digits (Arabic-Indic, Devanagari, etc.), even if a caller enables {@code
   * Pattern.UNICODE_CHARACTER_CLASS} globally.
   */
  private static final Pattern AMOUNT_PATTERN =
    Pattern.compile("(?-U)\\d{1,15}(?:\\.\\d{1,4})?");

  /** Strict ASCII ISO-4217 alphabetic code: exactly three uppercase letters A–Z. */
  private static final Pattern CURRENCY_PATTERN = Pattern.compile("(?-U)[A-Z]{3}");

  private CurrencyPolicy() {}

  public static int scale(String currency) {
    if (currency == null || !CURRENCY_PATTERN.matcher(currency).matches())
      throw BusinessException.invalidCurrency(currency);
    try {
      int digits = Currency.getInstance(currency).getDefaultFractionDigits();
      if (digits < 0 || digits > 4) throw BusinessException.invalidCurrency(currency);
      return digits;
    } catch (IllegalArgumentException invalid) {
      throw BusinessException.invalidCurrency(currency);
    }
  }

  public static BigDecimal exact(BigDecimal amount, String currency) {
    int digits = scale(currency);
    if (amount == null || amount.signum() < 0 || amount.compareTo(MAX_AMOUNT) > 0)
      throw BusinessException.validationError("Amount is outside NUMERIC(19,4) limits");
    try {
      return amount.setScale(digits, RoundingMode.UNNECESSARY);
    } catch (ArithmeticException invalid) {
      throw BusinessException.validationError("Amount has unsupported currency precision");
    }
  }

  public static BigDecimal parse(String amount) {
    if (amount == null || !AMOUNT_PATTERN.matcher(amount).matches())
      throw BusinessException.validationError("Invalid decimal amount");
    return new BigDecimal(amount);
  }

  public static Money fee(BigDecimal raw, String currency) {
    int digits = scale(currency);
    if (raw == null || raw.signum() < 0 || raw.compareTo(MAX_AMOUNT) > 0)
      throw BusinessException.validationError("Invalid fee amount");
    return new Money(raw.setScale(digits, FEE_ROUNDING), currency);
  }
}
