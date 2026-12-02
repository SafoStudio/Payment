package com.safostudio.payment.fee.api;

import com.safostudio.payment.fee.api.input.FeeInput;
import com.safostudio.payment.fee.domain.Fee;
import com.safostudio.payment.fee.domain.FeeType;
import com.safostudio.payment.fee.dto.FeeResponse;
import com.safostudio.payment.fee.service.FeeService;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.graphql.data.method.annotation.Argument;
import org.springframework.graphql.data.method.annotation.MutationMapping;
import org.springframework.graphql.data.method.annotation.QueryMapping;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.stereotype.Controller;

@Controller
@RequiredArgsConstructor
public class FeeController {

  private final FeeService feeService;

  @PreAuthorize("denyAll()")
  @QueryMapping
  public List<FeeResponse> feesByTransaction(@Argument UUID transactionId) {
    return feeService.getFeesByTransaction(transactionId);
  }

  @PreAuthorize("denyAll()")
  @QueryMapping
  public List<FeeResponse> feesByWallet(@Argument UUID walletId) {
    return feeService.getFeesByWallet(walletId);
  }

  @PreAuthorize("denyAll()")
  @MutationMapping
  public FeeResponse createFee(@Argument FeeInput input) {
    Fee fee =
        Fee.builder()
            .id(null)
            .transactionId(input.transactionId())
            .fromWalletId(input.fromWalletId())
            .toWalletId(input.toWalletId())
            .amount(input.amount())
            .currency(input.currency())
            .type(FeeType.valueOf(input.type()))
            .percentage(input.percentage())
            .calculationRule(input.calculationRule())
            .createdAt(Instant.now())
            .build();

    return feeService.saveFee(fee);
  }
}
