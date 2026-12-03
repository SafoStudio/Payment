/** Formats storage decimal strings without converting the amount to a JS number. */
export function formatAmount(amount: string, currency: string, locale?: string): string {
  const match = /^(-?)([0-9]{1,15})(?:\.([0-9]{1,4}))?$/.exec(amount);
  if (!match || !/^[A-Z]{3}$/.test(currency)) return amount;
  try {
    const fraction = (match[3] ?? '').replace(/0+$/, '');
    const standard = new Intl.NumberFormat(locale, { style: 'currency', currency });
    const digits = Math.max(standard.resolvedOptions().minimumFractionDigits ?? 0, fraction.length);
    const formatter = new Intl.NumberFormat(locale, {
      style: 'currency',
      currency,
      minimumFractionDigits: digits,
      maximumFractionDigits: digits,
    });
    const integer = BigInt(match[2]);
    const negative = match[1] === '-' && (integer !== 0n || fraction.length > 0);
    const signed = negative ? (integer === 0n ? -0 : -integer) : integer;
    return formatter
      .formatToParts(signed)
      .map((part) => (part.type === 'fraction' ? fraction.padEnd(digits, '0') : part.value))
      .join('');
  } catch {
    return amount;
  }
}
