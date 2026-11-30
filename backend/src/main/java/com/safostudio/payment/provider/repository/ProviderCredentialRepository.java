package com.safostudio.payment.provider.repository;

import com.safostudio.payment.provider.domain.ProviderCredential;
import org.springframework.data.repository.CrudRepository;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Repository
public interface ProviderCredentialRepository extends CrudRepository<ProviderCredential, UUID> {

  List<ProviderCredential> findByProviderId(UUID providerId);

  Optional<ProviderCredential> findByProviderIdAndCredentialKey(UUID providerId, String credentialKey);

}
