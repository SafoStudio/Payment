import { describe, expect, it } from 'vitest';
import { RequestLifetime, StaleRequestError } from './request-lifetime';

describe('RequestLifetime', () => {
  it('aborts requests and rejects a delayed result after logout or identity replacement', () => {
    const lifetime = new RequestLifetime();
    const previous = lifetime.capture();
    lifetime.invalidate();
    expect(previous.aborted).toBe(true);
    expect(() => lifetime.requireCurrent(previous)).toThrow(StaleRequestError);
    lifetime.requireCurrent(lifetime.capture());
  });

  it('keeps independent organization/tab lifetimes separate', () => {
    const a = new RequestLifetime();
    const b = new RequestLifetime();
    const signalB = b.capture();
    a.invalidate();
    expect(signalB.aborted).toBe(false);
    expect(b.isCurrent(signalB)).toBe(true);
  });

  it('prevents an old result from applying after returning to the same organization', async () => {
    const lifetime = new RequestLifetime();
    const firstVisit = lifetime.capture();
    const pending = Promise.resolve('old data');
    lifetime.invalidate();
    lifetime.invalidate();
    await pending;
    expect(() => lifetime.requireCurrent(firstVisit)).toThrow(StaleRequestError);
  });
});
