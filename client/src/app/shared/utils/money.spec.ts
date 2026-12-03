import { describe, expect, it } from 'vitest';
import { formatAmount } from './money';

describe('exact decimal money formatting', () => {
  it('preserves cents at the storage maximum without binary floating point', () => {
    expect(formatAmount('999999999999999.99', 'USD', 'en-US')).toBe('$999,999,999,999,999.99');
  });
  it('preserves internal precision instead of silently rounding away sub-cent digits', () => {
    expect(formatAmount('1234.1234', 'USD', 'en-US')).toBe('$1,234.1234');
    expect(formatAmount('1.2000', 'USD', 'en-US')).toBe('$1.20');
  });
  it('uses currency fraction digits and locale separators', () => {
    expect(formatAmount('100', 'JPY', 'en-US')).toBe('¥100');
    expect(formatAmount('1.001', 'KWD', 'en-US')).toBe('KWD\u00a01.001');
    expect(formatAmount('1234.56', 'EUR', 'de-DE')).toBe('1.234,56\u00a0€');
  });
  it('preserves the sign of a fractional debit but normalizes negative zero', () => {
    expect(formatAmount('-0.01', 'USD', 'en-US')).toBe('-$0.01');
    expect(formatAmount('-0.0000', 'USD', 'en-US')).toBe('$0.00');
  });
  it('returns invalid input unchanged rather than manufacturing a monetary value', () => {
    for (const value of ['', ' 1', '1e2', 'NaN', 'Infinity', '1.12345', '+1'])
      expect(formatAmount(value, 'USD', 'en-US')).toBe(value);
    expect(formatAmount('1.00', 'INVALID', 'en-US')).toBe('1.00');
  });
});
