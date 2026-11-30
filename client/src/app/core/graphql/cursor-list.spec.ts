import { describe, expect, it, vi } from 'vitest';
import { CursorList } from './cursor-list';

function deferredPage() {
  let resolve!: (page: { items: string[]; hasMore: boolean; nextCursor?: string }) => void;
  const promise = new Promise<Parameters<typeof resolve>[0]>((complete) => {
    resolve = complete;
  });
  return { promise, resolve };
}

describe('CursorList', () => {
  it('keeps the newest results when filters change before the first page finishes', async () => {
    const stale = deferredPage();
    const current = deferredPage();
    const fetchPage = vi
      .fn()
      .mockReturnValueOnce(stale.promise)
      .mockReturnValueOnce(current.promise);
    const list = new CursorList<string>(fetchPage);

    const firstLoad = list.reload();
    const secondLoad = list.reload();
    stale.resolve({ items: ['old filter'], hasMore: true, nextCursor: 'old cursor' });
    await firstLoad;
    expect(list.loading()).toBe(true);
    expect(list.items()).toEqual([]);

    current.resolve({ items: ['new filter'], hasMore: false });
    await secondLoad;
    expect(list.items()).toEqual(['new filter']);
    expect(list.hasMore()).toBe(false);
  });

  it('ignores a page started before reload', async () => {
    const stale = deferredPage();
    const fetchPage = vi
      .fn()
      .mockResolvedValueOnce({ items: ['first'], hasMore: true, nextCursor: 'next' })
      .mockReturnValueOnce(stale.promise)
      .mockResolvedValueOnce({ items: ['replacement'], hasMore: false });
    const list = new CursorList<string>(fetchPage);

    await list.reload();
    const more = list.loadMore();
    await list.reload();
    stale.resolve({ items: ['old next page'], hasMore: false });
    await more;

    expect(list.items()).toEqual(['replacement']);
    expect(list.loadingMore()).toBe(false);
    expect(fetchPage.mock.calls).toEqual([[null], ['next'], [null]]);
  });

  it('keeps the loaded rows and retries the same cursor after a pagination failure', async () => {
    const fetchPage = vi
      .fn()
      .mockResolvedValueOnce({ items: ['first'], hasMore: true, nextCursor: 'next' })
      .mockRejectedValueOnce(new Error('Temporary failure'))
      .mockResolvedValueOnce({ items: ['second'], hasMore: false });
    const list = new CursorList<string>(fetchPage);

    await list.reload();
    await list.loadMore();
    expect(list.items()).toEqual(['first']);
    expect(list.error()).toBeNull();
    expect(list.paginationError()?.message).toBe('Temporary failure');
    expect(list.hasMore()).toBe(true);

    await list.loadMore();
    expect(list.items()).toEqual(['first', 'second']);
    expect(list.paginationError()).toBeNull();
    expect(list.hasMore()).toBe(false);
    expect(fetchPage.mock.calls).toEqual([[null], ['next'], ['next']]);
  });
});
