import {
  CreateFeeRuleDocument,
  DeleteFeeRuleDocument,
  FeeRulesDocument,
  UpdateFeeRuleDocument,
  type CreateFeeRuleInput,
  type FeeRulesQuery,
} from '@core/graphql/graphql';
import { mutate, queryFromNetwork } from '@core/graphql/request';

export type FeeRule = FeeRulesQuery['feeRules'][number];

export const feesApi = {
  async list(): Promise<readonly FeeRule[]> {
    return (await queryFromNetwork(FeeRulesDocument, {})).feeRules;
  },

  save(input: CreateFeeRuleInput, id?: string) {
    return id
      ? mutate(UpdateFeeRuleDocument, { input: { ...input, id } })
      : mutate(CreateFeeRuleDocument, { input });
  },

  async remove(id: string): Promise<void> {
    const { deleteFeeRule } = await mutate(DeleteFeeRuleDocument, { id });
    if (!deleteFeeRule) throw new Error('The fee rule could not be deleted.');
  },
};
