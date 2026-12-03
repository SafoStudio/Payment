import { Injectable, computed, effect, inject, signal, DestroyRef } from '@angular/core';
import { NavigationStart, Router } from '@angular/router';
import { CombinedError } from '@urql/core';
import { AuthService } from '@core/auth/auth.service';
import { OrganizationApi } from '@core/graphql/organization-api';
import {
  CurrentOrganizationDocument,
  MyOrganizationsDocument,
  type OrganizationContextFragment,
} from '@core/graphql/graphql';
import {
  identityRequests,
  RequestLifetime,
  StaleRequestError,
  type OrganizationScope,
} from '@core/graphql/request-lifetime';

@Injectable({ providedIn: 'root' })
export class OrganizationContext {
  private readonly api = inject(OrganizationApi);
  private readonly auth = inject(AuthService);
  private readonly router = inject(Router);
  private readonly destroy = inject(DestroyRef);
  private readonly lifetime = new RequestLifetime();
  private directoryGeneration = 0;
  private readonly current = signal<OrganizationContextFragment | null>(null);
  private readonly partition = signal<OrganizationScope | null>(null);
  private readonly directory = signal<OrganizationContextFragment[]>([]);
  readonly view = this.current.asReadonly();
  readonly scope = this.partition.asReadonly();
  readonly organizations = this.directory.asReadonly();
  readonly loading = signal(false);
  readonly directoryError = signal('');
  readonly permissions = computed(() => this.current()?.permissions ?? []);
  private identityId = this.auth.user()?.id ?? null;

  constructor() {
    if (this.identityId) void this.refreshDirectory();
    effect(() => {
      const user = this.auth.user();
      if ((user?.id ?? null) === this.identityId) return;
      this.identityId = user?.id ?? null;
      this.clear();
      this.directory.set([]);
      this.directoryGeneration++;
      if (user) void this.refreshDirectory();
    });
    const subscription = this.router.events.subscribe((event) => {
      if (
        event instanceof NavigationStart &&
        !/^\/organizations\/[0-9a-f-]{36}\/sandbox(?:\/|$)/i.test(event.url)
      )
        this.clear();
    });
    this.destroy.onDestroy(() => {
      subscription.unsubscribe();
      this.directoryGeneration++;
      this.clear();
    });
  }

  can(permission: string): boolean {
    return this.permissions().includes(permission);
  }
  handleFailure(scope: OrganizationScope, error: unknown): boolean {
    if (!this.isCurrent(scope) || !(error instanceof CombinedError)) return false;
    if (
      !error.graphQLErrors.some(
        (item) =>
          item.extensions['classification'] === 'FORBIDDEN' ||
          item.extensions['code'] === 'ACCESS_DENIED',
      )
    )
      return false;
    this.clear();
    void this.router.navigate(['/forbidden']);
    return true;
  }
  isCurrent(scope: OrganizationScope): boolean {
    return this.partition() === scope && !scope.signal.aborted;
  }

  async select(organizationId: string): Promise<void> {
    this.clear();
    const scope = Object.freeze({
      organizationId,
      environment: 'SANDBOX' as const,
      signal: AbortSignal.any([this.lifetime.capture(), identityRequests.capture()]),
    });
    this.partition.set(scope);
    this.loading.set(true);
    try {
      const data = await this.api.query(CurrentOrganizationDocument, {}, scope);
      if (!this.isCurrent(scope)) throw new StaleRequestError();
      this.current.set(data.currentOrganization);
      this.directory.update((rows) =>
        rows.some((row) => row.organization.id === organizationId)
          ? rows.map((row) =>
              row.organization.id === organizationId ? data.currentOrganization : row,
            )
          : [...rows, data.currentOrganization],
      );
    } catch (error) {
      if (!this.isCurrent(scope)) throw new StaleRequestError();
      this.clear();
      throw error;
    } finally {
      if (this.isCurrent(scope)) this.loading.set(false);
    }
  }

  async refresh(): Promise<void> {
    const scope = this.scope();
    if (scope) await this.select(scope.organizationId);
  }

  clear(): void {
    this.lifetime.invalidate();
    this.partition.set(null);
    this.current.set(null);
    this.loading.set(false);
  }

  async refreshDirectory(): Promise<void> {
    const generation = ++this.directoryGeneration;
    const identity = identityRequests.capture();
    this.directoryError.set('');
    try {
      const data = await this.api.query(MyOrganizationsDocument, {});
      if (generation === this.directoryGeneration && identityRequests.isCurrent(identity))
        this.directory.set(data.myOrganizations);
    } catch (error) {
      if (generation === this.directoryGeneration && identityRequests.isCurrent(identity)) {
        this.directory.set([]);
        this.directoryError.set(
          error instanceof Error ? error.message : 'Unable to load organizations',
        );
      }
    }
  }
}
