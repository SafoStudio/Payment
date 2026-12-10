package com.safostudio.payment.provider.crypto;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;

class CryptoServiceTest {
  private static final String K1 = "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=";
  private static final String K2 = "AQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQE=";

  @Test
  void authenticatesPartitionAndUsesRandomIv() {
    var crypto = new CryptoService(K1, 1, "");
    var encrypted = crypto.encrypt("secret", "entity/SANDBOX/account/api_key");
    assertEquals(
        "secret", crypto.decrypt(encrypted.ciphertext(), 1, "entity/SANDBOX/account/api_key"));
    assertNotEquals(
        encrypted.ciphertext(),
        crypto.encrypt("secret", "entity/SANDBOX/account/api_key").ciphertext());
    assertThrows(
        CryptoService.CryptoOperationException.class,
        () -> crypto.decrypt(encrypted.ciphertext(), 1, "entity/LIVE/account/api_key"));
    assertThrows(
        CryptoService.CryptoOperationException.class,
        () -> crypto.decrypt(encrypted.ciphertext(), 1, "entity/SANDBOX/other/api_key"));
    assertFalse(encrypted.toString().contains(encrypted.ciphertext()));
  }

  @Test
  void rotatesWithOldKeyAndFailsClosedWhenKeyIsRemovedOrDataIsCorrupt() {
    var old = new CryptoService(K1, 1, "").encrypt("secret", "scope");
    var rotated = new CryptoService(K2, 2, "1:" + K1);
    var next = rotated.encrypt(rotated.decrypt(old.ciphertext(), 1, "scope"), "scope");
    assertEquals(2, next.keyVersion());
    assertEquals("secret", new CryptoService(K2, 2, "").decrypt(next.ciphertext(), 2, "scope"));
    assertThrows(
        CryptoService.CryptoOperationException.class,
        () -> new CryptoService(K2, 2, "").decrypt(old.ciphertext(), 1, "scope"));
    assertThrows(
        CryptoService.CryptoOperationException.class, () -> rotated.decrypt("corrupt", 2, "scope"));
    assertThrows(IllegalStateException.class, () -> new CryptoService(K1, 1, "1:" + K2));
  }
}
