import { ChangeDetectionStrategy, Component, inject } from '@angular/core';
import { RouterLink } from '@angular/router';
import { UiTextPipe } from '@core/localization/ui-text.pipe';
import { OrganizationContext } from '@core/organization/organization-context';

@Component({
  selector: 'app-organization-help',
  imports: [RouterLink, UiTextPipe],
  changeDetection: ChangeDetectionStrategy.OnPush,
  template: `
    <section class="workspace" [attr.aria-label]="'Docs & FAQ' | uiText">
      <h2 class="workspace__title">{{ 'Docs & FAQ' | uiText }}</h2>
      <p>
        {{
          'Learn how to connect a test provider, integrate a store and track payments in your organization.'
            | uiText
        }}
      </p>
      @for (topic of topics; track topic.question) {
        <details class="ui-panel topic">
          <summary>{{ topic.question | uiText }}</summary>
          <p>{{ topic.answer | uiText }}</p>
          @if (topic.link && context.can(topic.link.permission)) {
            <a [routerLink]="['../', topic.link.path]">{{ topic.link.label | uiText }}</a>
          }
        </details>
      }
    </section>
  `,
  styles: `
    .topic summary {
      font-weight: 600;
      cursor: pointer;
    }
    .topic p {
      max-inline-size: 72ch;
      margin-block: var(--space-sm);
    }
  `,
})
export class OrganizationHelpPage {
  protected readonly context = inject(OrganizationContext);

  protected readonly topics = [
    {
      question: 'Where do I start?',
      answer:
        'Your organization is a workspace for members, payment integrations and records. Use SANDBOX with test data. Request a PSP connection, then ask a platform operator to verify the binding and enable its capabilities.',
      link: {
        path: 'connections',
        label: 'Open PSP connections',
        permission: 'org:provider_connection:read',
      },
    },
    {
      question: 'How do I connect my online store?',
      answer:
        'Issue a SANDBOX API key with payment read and create permissions. Keep it on the store server. Send POST /api/v1/payments with a unique Idempotency-Key per order. A 202 response means the request was accepted. Check the payment status before marking the order paid.',
      link: { path: 'api-keys', label: 'Open API keys', permission: 'org:api_key:read' },
    },
    {
      question: 'How does my store receive payment updates?',
      answer:
        'Create a webhook endpoint for your server and choose the events you need. Verify each signature and deduplicate by event ID before processing. Use delivery history to check attempts and replay eligible deliveries.',
      link: { path: 'webhooks', label: 'Open webhooks', permission: 'org:webhook:read' },
    },
    {
      question: 'How do refunds, balances and payouts work?',
      answer:
        'A refund request belongs to the original payment and is limited by its captured amount. Financial execution requires the applicable approvals. Accounts shows ledger movements. Payouts requires available funds, a verified destination and independent approval.',
      link: { path: 'payouts', label: 'Open payouts', permission: 'org:payout:read' },
    },
    {
      question: 'How do I share access with my team?',
      answer:
        'Invite the person in Members and select a role appropriate to their work. Access is limited to the organization and the permissions of that role. In Audit, authorized members can review recorded actions.',
      link: { path: 'members', label: 'Open members', permission: 'org:member:read' },
    },
    {
      question: 'What should I do if a payment stays pending?',
      answer:
        'Keep the payment ID and check its current status. Retry the same order with its original idempotency key if your request was interrupted. If you need help, an organization owner can give a platform support operator temporary access to that specific payment.',
      link: {
        path: 'payment-support',
        label: 'Open payment support',
        permission: 'org:support_access:grant',
      },
    },
  ];
}
