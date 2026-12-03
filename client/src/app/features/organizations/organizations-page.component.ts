import {
  ChangeDetectionStrategy,
  Component,
  DestroyRef,
  inject,
  signal,
  type OnInit,
} from '@angular/core';
import { FormsModule } from '@angular/forms';
import { RouterLink } from '@angular/router';
import { AuthService } from '@core/auth/auth.service';
import { OrganizationApi } from '@core/graphql/organization-api';
import {
  MyOrganizationsDocument,
  CurrentOrganizationDocument,
  OrganizationMembersDocument,
  OrganizationInvitationsDocument,
  CreateOrganizationDocument,
  InviteOrganizationMemberDocument,
  RevokeOrganizationInvitationDocument,
  UpdateOrganizationMemberDocument,
  TransferOrganizationOwnershipDocument,
  type OrganizationContextFragment,
  type OrganizationMembersQuery,
  type OrganizationInvitationsQuery,
  type OrganizationRole,
  type MembershipStatus,
} from '@core/graphql/graphql';

type Member = OrganizationMembersQuery['organizationMembers'][number];
@Component({
  selector: 'app-organizations-page',
  imports: [FormsModule, RouterLink],
  templateUrl: './organizations-page.component.html',
  changeDetection: ChangeDetectionStrategy.OnPush,
})
export class OrganizationsPageComponent implements OnInit {
  protected readonly auth = inject(AuthService);
  private readonly api = inject(OrganizationApi);
  private readonly destroy = inject(DestroyRef);
  protected readonly organizations = signal<OrganizationContextFragment[]>([]);
  protected readonly selected = signal<OrganizationContextFragment | null>(null);
  protected readonly members = signal<Member[]>([]);
  protected readonly invitations = signal<OrganizationInvitationsQuery['organizationInvitations']>(
    [],
  );
  protected readonly loading = signal(false);
  protected readonly busy = signal(false);
  protected readonly error = signal('');
  protected readonly message = signal('');
  protected name = '';
  protected email = '';
  protected invitationRole: OrganizationRole = 'VIEWER';
  private generation = 0;
  ngOnInit(): void {
    void this.reload();
  }
  protected can(permission: string): boolean {
    return this.selected()?.permissions.includes(permission) ?? false;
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
  protected async reload(): Promise<void> {
    const generation = ++this.generation;
    this.loading.set(true);
    this.selected.set(null);
    this.members.set([]);
    this.invitations.set([]);
    this.error.set('');
    try {
      const data = await this.api.query(MyOrganizationsDocument, {});
      if (generation === this.generation && !this.destroy.destroyed)
        this.organizations.set(data.myOrganizations);
    } catch (e) {
      this.fail(e);
    } finally {
      if (generation === this.generation && !this.destroy.destroyed) this.loading.set(false);
    }
  }
  protected async select(id: string): Promise<void> {
    const generation = ++this.generation;
    this.invitationRole = 'VIEWER';
    this.loading.set(true);
    this.selected.set(null);
    this.members.set([]);
    this.invitations.set([]);
    this.error.set('');
    try {
      const { currentOrganization: view } = await this.api.query(
        CurrentOrganizationDocument,
        {},
        id,
      );
      const [members, invitations] = await Promise.all([
        view.permissions.includes('org:member:read')
          ? this.api.query(OrganizationMembersDocument, {}, id).then((r) => r.organizationMembers)
          : Promise.resolve([]),
        view.permissions.includes('org:member:invite')
          ? this.api
              .query(OrganizationInvitationsDocument, {}, id)
              .then((r) => r.organizationInvitations)
          : Promise.resolve([]),
      ]);
      if (generation !== this.generation || this.destroy.destroyed) return;
      this.selected.set(view);
      this.members.set(members);
      this.invitations.set(invitations);
      this.organizations.update((items) => items.map((o) => (o.organization.id === id ? view : o)));
    } catch (e) {
      if (generation === this.generation) this.fail(e);
    } finally {
      if (generation === this.generation && !this.destroy.destroyed) this.loading.set(false);
    }
  }
  protected async verifyEmail(): Promise<void> {
    await this.run(async () => {
      const response = await fetch('/auth/request-email-verification', {
        method: 'POST',
        credentials: 'include',
      });
      if (!response.ok)
        throw new Error(
          response.status === 503
            ? 'Email delivery is unavailable. Please try later.'
            : 'Unable to send verification email. Please try later.',
        );
      this.message.set(
        'Verification link sent. Check your email, then return and refresh your account.',
      );
    });
  }
  protected async refreshIdentity(): Promise<void> {
    await this.auth.loadSession();
    await this.reload();
  }
  protected async create(): Promise<void> {
    await this.run(async () => {
      const result = await this.api.mutate(CreateOrganizationDocument, { name: this.name });
      this.name = '';
      await this.reload();
      await this.select(result.createOrganization.organization.id);
    });
  }
  protected async invite(): Promise<void> {
    const org = this.selected()?.organization.id;
    if (!org) return;
    await this.run(async () => {
      await this.api.mutate(
        InviteOrganizationMemberDocument,
        { email: this.email, role: this.invitationRole },
        org,
      );
      this.email = '';
      this.message.set(
        'Invitation sent. A new invitation replaces any previous pending link for this email.',
      );
      await this.select(org);
    });
  }
  protected async revoke(id: string): Promise<void> {
    const org = this.selected()?.organization.id;
    if (!org) return;
    await this.run(async () => {
      await this.api.mutate(RevokeOrganizationInvitationDocument, { id }, org);
      await this.select(org);
    });
  }
  protected async change(member: Member, role: string, status: string): Promise<void> {
    const org = this.selected()?.organization.id;
    if (!org) return;
    await this.run(async () => {
      await this.api.mutate(
        UpdateOrganizationMemberDocument,
        {
          id: member.membership.id,
          version: member.membership.version,
          role: role as OrganizationRole,
          status: status as MembershipStatus,
        },
        org,
      );
      await this.select(org);
    });
  }
  protected async transfer(member: Member): Promise<void> {
    const org = this.selected()?.organization.id;
    if (
      !org ||
      !confirm('Transfer ownership to ' + member.email + '? Your role will become ADMIN.')
    )
      return;
    await this.run(async () => {
      await this.api.mutate(
        TransferOrganizationOwnershipDocument,
        { memberId: member.membership.id, version: member.membership.version },
        org,
      );
      await this.select(org);
      this.message.set('Ownership transferred.');
    });
  }
  private async run(action: () => Promise<void>): Promise<void> {
    if (this.busy()) return;
    this.busy.set(true);
    this.error.set('');
    this.message.set('');
    try {
      await action();
    } catch (e) {
      this.fail(e);
    } finally {
      if (!this.destroy.destroyed) this.busy.set(false);
    }
  }
  private fail(error: unknown): void {
    if (!this.destroy.destroyed)
      this.error.set(error instanceof Error ? error.message : 'Request failed. Please retry.');
  }
}
