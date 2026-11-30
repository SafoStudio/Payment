import {
  ChangeDetectionStrategy,
  Component,
  computed,
  inject,
  signal,
  type OnInit,
} from '@angular/core';
import { ActivatedRoute, RouterLink } from '@angular/router';
import { AuthService } from '@core/auth/auth.service';
import { toAppError, type AppError } from '@core/graphql/error-handler';
import {
  ActivateUserDocument,
  AssignRolesDocument,
  BlockUserDocument,
  DeleteUserDocument,
  UpdateUserDocument,
  UserDocument,
  type UpdateUserInput,
  type UserQuery,
} from '@core/graphql/graphql';
import { mutate, queryFromNetwork } from '@core/graphql/request';
import { formatAmount } from '@shared/utils/money';
import { formatDate } from '@shared/utils/date';
import { userStatusClass, walletStatusClass } from '@shared/utils/status';
import { UserProfileFormComponent } from './user-profile-form.component';

const userActions = {
  block: (id: string) => mutate(BlockUserDocument, { id }),
  activate: (id: string) => mutate(ActivateUserDocument, { id }),
  delete: (id: string) => mutate(DeleteUserDocument, { id }),
};

@Component({
  selector: 'app-user-detail-page',
  imports: [RouterLink, UserProfileFormComponent],
  templateUrl: './user-detail-page.component.html',
  styleUrl: './user-detail-page.component.scss',
  changeDetection: ChangeDetectionStrategy.OnPush,
})
export class UserDetailPageComponent implements OnInit {
  private readonly userId = inject(ActivatedRoute).snapshot.paramMap.get('id') ?? '';
  private readonly auth = inject(AuthService);

  protected readonly user = signal<UserQuery['user'] | null>(null);
  protected readonly loading = signal(true);
  protected readonly error = signal<AppError | null>(null);
  protected readonly busy = signal(false);
  protected readonly actionError = signal<string | null>(null);
  protected readonly allRoles = ['ADMIN', 'MERCHANT', 'SUPPORT'] as const;
  protected readonly canUpdate = computed(() => this.auth.hasPermission('user:update'));
  protected readonly canBlock = computed(() => this.auth.hasPermission('user:block'));
  protected readonly canAssignRole = computed(() => this.auth.hasPermission('user:assign_role'));
  protected readonly formatAmount = formatAmount;
  protected readonly formatDate = formatDate;
  protected readonly statusClass = userStatusClass;
  protected readonly walletStatusClass = walletStatusClass;

  ngOnInit(): void {
    void this.reload();
  }

  protected async reload(): Promise<void> {
    this.loading.set(true);
    this.error.set(null);
    try {
      await this.refresh();
    } catch (error) {
      this.error.set(toAppError(error));
    } finally {
      this.loading.set(false);
    }
  }

  protected saveProfile(input: UpdateUserInput): Promise<void> {
    if (!this.canUpdate()) return Promise.resolve();
    return this.run(() => mutate(UpdateUserDocument, { id: this.userId, input }));
  }

  protected changeStatus(action: keyof typeof userActions): Promise<void> {
    if (!this.canBlock()) return Promise.resolve();
    return this.run(() => userActions[action](this.userId));
  }

  protected hasRole(code: string): boolean {
    return this.user()?.roles.includes(code) ?? false;
  }

  protected async toggleRole(code: string, checkbox: HTMLInputElement): Promise<void> {
    const user = this.user();
    checkbox.checked = this.hasRole(code);
    if (!user || !this.canAssignRole() || this.busy()) return;

    const roles = new Set(user.roles);
    if (!roles.delete(code)) roles.add(code);
    if (!roles.size) {
      this.actionError.set('A user must have at least one role.');
      return;
    }
    await this.run(() =>
      mutate(AssignRolesDocument, { userId: this.userId, roleCodes: [...roles] }),
    );
  }

  private async refresh(): Promise<void> {
    const { user } = await queryFromNetwork(UserDocument, { id: this.userId });
    this.user.set(user);
  }

  private async run(action: () => Promise<unknown>): Promise<void> {
    if (this.busy()) return;
    this.busy.set(true);
    this.actionError.set(null);
    try {
      await action();
      await this.refresh();
    } catch (error) {
      this.actionError.set(toAppError(error).message);
    } finally {
      this.busy.set(false);
    }
  }
}
