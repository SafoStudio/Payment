package com.safostudio.payment.merchant;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.safostudio.payment.merchant.domain.ApiKeyToken;
import com.safostudio.payment.merchant.service.ApiKeys;
import java.util.HashSet;
import org.junit.jupiter.api.Test;

class ApiKeyTokenTest {
  @Test
  void randomSecretsRoundTripWithoutExposingCredentialsInDiagnostics() {
    var secrets = new HashSet<String>();
    for (int i = 0; i < 100; i++) {
      var token = ApiKeyToken.generate();
      assertEquals(token, ApiKeyToken.parse(token.secret()));
      assertEquals(84, token.secret().length());
      assertTrue(token.secret().startsWith(token.prefix() + "_"));
      assertTrue(token.hash().matches("[0-9a-f]{64}"));
      assertTrue(secrets.add(token.secret()));
      assertFalse(token.toString().contains(token.secret()));
      assertFalse(token.toString().contains(token.hash()));
      assertFalse(new ApiKeys.Issued(null, token.secret()).toString().contains(token.secret()));
    }
  }

  @Test
  void malformedCredentialsCannotBeNormalizedIntoValidKeys() {
    var token = ApiKeyToken.generate();
    for (var invalid :
        new String[] {
          "",
          "Bearer " + token.secret(),
          " " + token.secret(),
          token.secret() + "\n",
          token.secret().replace("sbx", "live"),
          token.prefix()
        }) {
      assertThrows(IllegalArgumentException.class, () -> ApiKeyToken.parse(invalid));
    }
    assertThrows(IllegalArgumentException.class, () -> ApiKeyToken.parse(null));
    var changed = token.secret().substring(0, 83) + (token.secret().endsWith("A") ? "B" : "A");
    assertNotEquals(token.hash(), ApiKeyToken.parse(changed).hash());
  }
}
