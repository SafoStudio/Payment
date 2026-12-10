import { UiTextPipe } from '@core/localization/ui-text.pipe';
import { UiLanguageService } from '@core/localization/ui-language.service';
import {
  ChangeDetectionStrategy,
  Component,
  DestroyRef,
  effect,
  inject,
  signal,
} from '@angular/core';
import { FormsModule } from '@angular/forms';
import { OrganizationContext } from '@core/organization/organization-context';
import { OrganizationApi } from '@core/graphql/organization-api';
import {
  OrganizationMembersDocument,
  OrganizationInvitationsDocument,
  InviteOrganizationMemberDocument,
  RevokeOrganizationInvitationDocument,
  UpdateOrganizationMemberDocument,
  TransferOrganizationOwnershipDocument,
  type OrganizationMembersQuery,
  type OrganizationInvitationsQuery,
  type OrganizationRole,
  type MembershipStatus,
} from '@core/graphql/graphql';
import type { OrganizationScope } from '@core/graphql/request-lifetime';

type Member = OrganizationMembersQuery['organizationMembers'][number];
@Component({
  selector: 'app-organization-members',
  imports: [UiTextPipe, FormsModule],
  templateUrl: './organization-members.page.html',
  changeDetection: ChangeDetectionStrategy.OnPush,
})
export class OrganizationMembersPage {
  private readonly locale = inject(UiLanguageService);
  private readonly context = inject(OrganizationContext);
  private readonly api = inject(OrganizationApi);
  private readonly destroy = inject(DestroyRef);
  protected readonly members = signal<Member[]>([]);
  protected readonly invitations = signal<OrganizationInvitationsQuery['organizationInvitations']>(
    [],
  );
  protected readonly selected = this.context.view;
  protected readonly busy = signal(false);
  protected readonly loading = signal(false);
  protected readonly error = signal('');
  protected readonly message = signal('');
  protected email = '';
  protected invitationRole: OrganizationRole = 'VIEWER';
  private generation = 0;

  constructor() {
    effect(() => {
      const scope = this.context.scope();
      const view = this.context.view();
      this.generation++;
      this.members.set([]);
      this.invitations.set([]);
      this.error.set('');
      this.message.set('');
      this.email = '';
      this.invitationRole = 'VIEWER';
      this.busy.set(false);
      if (scope && view) void this.load(scope);
    });
    this.destroy.onDestroy(() => this.generation++);
  }

  protected can(permission: string): boolean {
    return this.context.can(permission);
  }
  protected roles(): OrganizationRole[] {
    return this.selected()?.membership.role === 'OWNER'
      ? ['ADMIN', 'FINANCE', 'DEVELOPER', 'VIEWER']
      : ['FINANCE', 'DEVELOPER', 'VIEWER'];
  }
  protected manageable(member: Member): boolean {
    return (
      this.can('org:member:manage') &&
      member.membership.role !== 'OWNER' &&
      (this.selected()?.membership.role === 'OWNER' || member.membership.role !== 'ADMIN')
    );
  }
  private async load(scope: OrganizationScope): Promise<void> {
    const generation = this.generation;
    this.loading.set(true);
    try {
      const [members, invitations] = await Promise.all([
        this.api.query(OrganizationMembersDocument, {}, scope),
        this.can('org:member:invite')
          ? this.api
              .query(OrganizationInvitationsDocument, {}, scope)
              .then((r) => r.organizationInvitations)
          : Promise.resolve([]),
      ]);
      if (!this.current(scope, generation)) return;
      this.members.set(members.organizationMembers);
      this.invitations.set(invitations);
    } catch (error) {
      if (this.current(scope, generation) && !this.context.handleFailure(scope, error))
        this.fail(error);
    } finally {
      if (this.current(scope, generation)) this.loading.set(false);
    }
  }
  protected async invite(): Promise<void> {
    const variables = { email: this.email, role: this.invitationRole };
    await this.run((scope) => this.api.mutate(InviteOrganizationMemberDocument, variables, scope));
  }
  protected async revoke(id: string): Promise<void> {
    await this.run((scope) => this.api.mutate(RevokeOrganizationInvitationDocument, { id }, scope));
  }
  protected async change(member: Member, role: string, status: string): Promise<void> {
    await this.run((scope) =>
      this.api.mutate(
        UpdateOrganizationMemberDocument,
        {
          id: member.membership.id,
          version: member.membership.version,
          role: role as OrganizationRole,
          status: status as MembershipStatus,
        },
        scope,
      ),
    );
  }
  protected async transfer(member: Member): Promise<void> {
    const confirmation = this.locale
      .translate('Transfer ownership to {email}? Your role will become ADMIN.')
      .replace('{email}', () => member.email);
    if (!confirm(confirmation)) return;
    await this.run((scope) =>
      this.api.mutate(
        TransferOrganizationOwnershipDocument,
        { memberId: member.membership.id, version: member.membership.version },
        scope,
      ),
    );
  }
  private async run(action: (scope: OrganizationScope) => Promise<unknown>): Promise<void> {
    const scope = this.context.scope();
    if (!scope || this.busy()) return;
    const generation = this.generation;
    this.busy.set(true);
    this.error.set('');
    try {
      await action(scope);
      if (this.current(scope, generation)) await this.context.refresh();
    } catch (error) {
      if (this.current(scope, generation) && !this.context.handleFailure(scope, error))
        this.fail(error);
    } finally {
      if (this.current(scope, generation)) this.busy.set(false);
    }
  }
  private current(scope: OrganizationScope, generation: number): boolean {
    return (
      !this.destroy.destroyed && generation === this.generation && this.context.isCurrent(scope)
    );
  }
  private fail(error: unknown): void {
    this.error.set(error instanceof Error ? error.message : 'Request failed');
  }
}
