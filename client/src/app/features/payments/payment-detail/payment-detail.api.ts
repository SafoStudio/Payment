import {
  CancelPaymentDocument,
  CreateRefundDocument,
  PaymentDetailDocument,
  PaymentRefundsDocument,
  type CreateRefundInput,
  type PaymentDetailQuery,
  type PaymentRefundsQuery,
} from '@core/graphql/graphql';
import { mutate, queryFromNetwork } from '@core/graphql/request';

export type PaymentDetails = PaymentDetailQuery['payment'];
export type PaymentRefund = NonNullable<PaymentRefundsQuery['refundsByPayment']>[number];

export const paymentDetailsApi = {
  async get(id: string) {
    return (await queryFromNetwork(PaymentDetailDocument, { id })).payment;
  },
  async refunds(paymentId: string) {
    return (await queryFromNetwork(PaymentRefundsDocument, { paymentId })).refundsByPayment ?? [];
  },
  cancel: (id: string) => mutate(CancelPaymentDocument, { id }),
  createRefund: (input: CreateRefundInput) => mutate(CreateRefundDocument, { input }),
};
