package com.safostudio.payment;

import com.safostudio.payment.user.auth.api.RegistrationController;
import com.safostudio.payment.user.auth.dto.RegisterRequest;
import com.safostudio.payment.wallet.service.WalletService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpStatus;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.transaction.annotation.Transactional;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

@SpringBootTest
class PaymentApplicationTests {

    @Autowired RegistrationController registration;
    @Autowired WalletService wallets;

    @Test
    void contextLoads() {
    }

    @Test
    @Transactional
    void registrationCreatesTheDefaultWalletThroughTheWalletModule() {
        var previousContext = SecurityContextHolder.getContext();
        try {
            var response = registration.register(
                    new RegisterRequest(UUID.randomUUID() + "@example.test", "Test", "Merchant", "test-password"),
                    new MockHttpServletRequest(), new MockHttpServletResponse());
            assertEquals(HttpStatus.CREATED, response.getStatusCode());
            var body = response.getBody();
            assertNotNull(body);
            var registeredWallets = wallets.getWalletsByUserId((UUID) body.get("userId"));
            assertEquals(1, registeredWallets.size());
            assertEquals("USD", registeredWallets.getFirst().getCurrency());
        } finally {
            SecurityContextHolder.setContext(previousContext);
        }
    }
}
