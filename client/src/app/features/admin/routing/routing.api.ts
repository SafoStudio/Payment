import {
  CreateRoutingRuleDocument,
  DeleteRoutingRuleDocument,
  DisableRoutingRuleDocument,
  EnableRoutingRuleDocument,
  ProvidersDocument,
  ResolveProviderDocument,
  RoutingRulesDocument,
  UpdateRoutingRuleDocument,
  type CreateRoutingRuleInput,
  type PaymentMethod,
  type ResolveProviderQueryVariables,
  type RoutingRulesQuery,
  type RoutingRulesQueryVariables,
  type UpdateRoutingRuleInput,
} from '@core/graphql/graphql';
import { mutate, queryFromNetwork } from '@core/graphql/request';

export type RoutingRuleRow = RoutingRulesQuery['routingRules']['items'][number];

export const paymentMethods: readonly { value: PaymentMethod; label: string }[] = [
  { value: 'CARD', label: 'Card' },
  { value: 'BANK_TRANSFER', label: 'Bank transfer' },
  { value: 'WALLET', label: 'Wallet' },
];

export const routingApi = {
  async rules(variables: RoutingRulesQueryVariables) {
    return (await queryFromNetwork(RoutingRulesDocument, variables)).routingRules;
  },
  async providerOptions() {
    const options: { value: string; label: string }[] = [];
    let after: string | null | undefined;
    do {
      const { providers } = await queryFromNetwork(ProvidersDocument, { limit: 100, after });
      options.push(
        ...providers.items.map((provider) => ({
          value: provider.id,
          label: `${provider.code} — ${provider.name}`,
        })),
      );
      after = providers.hasMore ? providers.nextCursor : null;
    } while (after);
    return options;
  },
  async resolve(variables: ResolveProviderQueryVariables) {
    return (await queryFromNetwork(ResolveProviderDocument, variables)).resolveProvider;
  },
  create: (input: CreateRoutingRuleInput) => mutate(CreateRoutingRuleDocument, { input }),
  update: (id: string, input: UpdateRoutingRuleInput) =>
    mutate(UpdateRoutingRuleDocument, { id, input }),
  setEnabled: (id: string, enabled: boolean) =>
    enabled
      ? mutate(EnableRoutingRuleDocument, { id })
      : mutate(DisableRoutingRuleDocument, { id }),
  remove: (id: string) => mutate(DeleteRoutingRuleDocument, { id }),
};
