package com.safostudio.payment.provider.service;

import com.safostudio.payment.provider.adapter.ProviderAdapterRegistry;
import com.safostudio.payment.provider.domain.Provider;
import com.safostudio.payment.provider.dto.CreateProviderRequest;
import com.safostudio.payment.provider.dto.ProviderResponse;
import com.safostudio.payment.provider.dto.UpdateProviderRequest;
import com.safostudio.payment.provider.repository.ProviderRepository;
import com.safostudio.payment.shared.exception.BusinessException;
import lombok.RequiredArgsConstructor;
import org.postgresql.util.PSQLException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.UUID;

@Service
@RequiredArgsConstructor
public class ProviderService {

  private final ProviderRepository providerRepository;
  private final ProviderCapabilityService capabilityService;
  private final ProviderCredentialService credentialService;
  private final ProviderAdapterRegistry adapterRegistry;

  public List<String> registeredAdapterKeys() {
    return adapterRegistry.adapterKeys();
  }

  @Transactional
  public ProviderResponse create(CreateProviderRequest request) {
    String adapterKey = adapterRegistry.get(request.adapterKey()).adapterKey();
    if (providerRepository.findByCode(request.code()).isPresent()) {
      throw BusinessException.providerAlreadyExists("code", request.code());
    }
    Provider provider = Provider.create(
            request.code(),
            request.name(),
            adapterKey,
            request.type(),
            request.config()
    );
    Provider saved = providerRepository.save(provider);
    return ProviderResponse.fromDomain(saved, List.of(), false);
  }

  @Transactional
  public ProviderResponse update(UUID id, UpdateProviderRequest request) {
    Provider provider = providerRepository.findById(id)
            .orElseThrow(() -> BusinessException.providerNotFound(id));
    String adapterKey = adapterRegistry.get(request.adapterKey()).adapterKey();
    if (!adapterRegistry.get(provider.getAdapterKey()).adapterKey().equals(adapterKey)) {
      throw BusinessException.validationError("Create a new provider to change adapters");
    }
    provider.update(request.name(), adapterKey, request.type(), request.config());
    Provider saved = providerRepository.save(provider);
    boolean hasCredentials = credentialService.hasCredentials(id);
    return ProviderResponse.fromDomain(saved, capabilityService.listByProvider(id), hasCredentials);
  }

  @Transactional
  public ProviderResponse activate(UUID id) {
    return changeStatus(id, Provider::activate);
  }

  @Transactional
  public ProviderResponse degrade(UUID id) {
    return changeStatus(id, Provider::degrade);
  }

  @Transactional
  public ProviderResponse disable(UUID id) {
    return changeStatus(id, Provider::disable);
  }

  @Transactional
  public ProviderResponse markChecked(UUID id) {
    Provider provider = providerRepository.findById(id)
            .orElseThrow(() -> BusinessException.providerNotFound(id));
    provider.markChecked(java.time.Instant.now());
    Provider saved = providerRepository.save(provider);
    boolean hasCredentials = credentialService.hasCredentials(id);
    return ProviderResponse.fromDomain(saved, capabilityService.listByProvider(id), hasCredentials);
  }

  @Transactional
  public void delete(UUID id) {
    try {
      if (providerRepository.deleteProvider(id) == 0) {
        throw BusinessException.providerNotFound(id);
      }
    } catch (DataIntegrityViolationException failure) {
      if (failure.getMostSpecificCause() instanceof PSQLException postgres
              && "23503".equals(postgres.getSQLState())
              && postgres.getServerErrorMessage() != null) {
        String referencedBy = postgres.getServerErrorMessage().getTable();
        if ("payments".equals(referencedBy) || "refunds".equals(referencedBy)) {
          throw BusinessException.providerInUse(id, referencedBy);
        }
      }
      throw failure;
    }
  }

  private ProviderResponse changeStatus(UUID id, java.util.function.Consumer<Provider> action) {
    Provider provider = providerRepository.findById(id)
            .orElseThrow(() -> BusinessException.providerNotFound(id));
    action.accept(provider);
    Provider saved = providerRepository.save(provider);
    boolean hasCredentials = credentialService.hasCredentials(id);
    return ProviderResponse.fromDomain(saved, capabilityService.listByProvider(id), hasCredentials);
  }
}
