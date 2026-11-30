import {
  ActivateProviderDocument,
  AddProviderCapabilityDocument,
  DegradeProviderDocument,
  DeleteProviderDocument,
  DisableProviderDocument,
  MarkProviderCheckedDocument,
  ProviderCredentialKeysDocument,
  ProviderDocument,
  RemoveProviderCapabilityDocument,
  RotateProviderCredentialDocument,
  SetProviderCredentialDocument,
  UpdateProviderCapabilityDocument,
  UpdateProviderDocument,
  type AddProviderCapabilityInput,
  type ProviderQuery,
  type ProviderStatus,
  type UpdateProviderInput,
} from '@core/graphql/graphql';
import { mutate, queryFromNetwork } from '@core/graphql/request';

export type ProviderDetails = NonNullable<ProviderQuery['provider']>;
export type Capability = ProviderDetails['capabilities'][number];

export const providerDetailsApi = {
  async get(id: string) {
    return (await queryFromNetwork(ProviderDocument, { id })).provider;
  },
  update: (id: string, input: UpdateProviderInput) => mutate(UpdateProviderDocument, { id, input }),
  async setStatus(id: string, status: ProviderStatus) {
    switch (status) {
      case 'ACTIVE':
        return mutate(ActivateProviderDocument, { id });
      case 'DEGRADED':
        return mutate(DegradeProviderDocument, { id });
      case 'DISABLED':
        return mutate(DisableProviderDocument, { id });
    }
  },
  markChecked: (id: string) => mutate(MarkProviderCheckedDocument, { id }),
  remove: (id: string) => mutate(DeleteProviderDocument, { id }),
  addCapability: (providerId: string, input: AddProviderCapabilityInput) =>
    mutate(AddProviderCapabilityDocument, { providerId, input }),
  updateCapability: (capabilityId: string, input: AddProviderCapabilityInput) =>
    mutate(UpdateProviderCapabilityDocument, { capabilityId, input }),
  removeCapability: (capabilityId: string) =>
    mutate(RemoveProviderCapabilityDocument, { capabilityId }),
  async credentials(providerId: string) {
    return (await queryFromNetwork(ProviderCredentialKeysDocument, { providerId }))
      .providerCredentialKeys;
  },
  setCredential: (providerId: string, credentialKey: string, value: string) =>
    mutate(SetProviderCredentialDocument, { providerId, input: { credentialKey, value } }),
  rotateCredential: (providerId: string, credentialKey: string, value: string) =>
    mutate(RotateProviderCredentialDocument, { providerId, input: { credentialKey, value } }),
};
