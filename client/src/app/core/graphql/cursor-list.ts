import { computed, signal } from '@angular/core';
import { toAppError, type AppError } from './error-handler';

interface CursorPage<Item> {
  items: readonly Item[];
  hasMore: boolean;
  nextCursor?: string | null;
}

export class CursorList<Item> {
  private readonly rows = signal<readonly Item[]>([]);
  private readonly busy = signal(true);
  private readonly fetchingMore = signal(false);
  private readonly loadError = signal<AppError | null>(null);
  private readonly moreError = signal<AppError | null>(null);
  private readonly nextCursor = signal<string | null>(null);
  private generation = 0;

  readonly items = this.rows.asReadonly();
  readonly loading = this.busy.asReadonly();
  readonly loadingMore = this.fetchingMore.asReadonly();
  readonly error = this.loadError.asReadonly();
  readonly paginationError = this.moreError.asReadonly();
  readonly hasMore = computed(() => Boolean(this.nextCursor()));

  constructor(private readonly fetchPage: (after: string | null) => Promise<CursorPage<Item>>) {}

  reload(): Promise<void> {
    this.generation++;
    this.busy.set(true);
    this.fetchingMore.set(false);
    this.loadError.set(null);
    this.moreError.set(null);
    this.rows.set([]);
    this.nextCursor.set(null);
    return this.load(null);
  }

  async loadMore(): Promise<void> {
    const cursor = this.nextCursor();
    if (!cursor || this.loading() || this.loadingMore()) return;
    this.fetchingMore.set(true);
    this.moreError.set(null);
    await this.load(cursor);
  }

  private async load(cursor: string | null): Promise<void> {
    const generation = this.generation;
    const busy = cursor ? this.fetchingMore : this.busy;
    const error = cursor ? this.moreError : this.loadError;
    try {
      const page = await this.fetchPage(cursor);
      if (generation !== this.generation) return;
      this.rows.update((rows) => (cursor ? [...rows, ...page.items] : page.items));
      this.nextCursor.set(page.hasMore ? (page.nextCursor ?? null) : null);
    } catch (failure) {
      if (generation === this.generation) error.set(toAppError(failure));
    } finally {
      if (generation === this.generation) busy.set(false);
    }
  }
}
