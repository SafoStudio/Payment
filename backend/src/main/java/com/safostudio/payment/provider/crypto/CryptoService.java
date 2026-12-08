package com.safostudio.payment.provider.crypto;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashMap;
import java.util.Map;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import org.jspecify.annotations.NonNull;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/** Versioned master keys. AAD binds a secret to its entity/environment/account/name. */
@Component
public class CryptoService {
  private final int activeVersion;
  private final Map<Integer, SecretKeySpec> keys;
  private final SecureRandom random = new SecureRandom();

  public CryptoService(
      @Value("${payment.provider.credentials-key}") String activeKey,
      @Value("${payment.provider.active-key-version:1}") int activeVersion,
      @Value("${payment.provider.previous-keys:}") String previousKeys) {
    if (activeVersion < 1) throw new IllegalStateException("Invalid master key version");
    this.activeVersion = activeVersion;
    Map<Integer, SecretKeySpec> ring = new HashMap<>();
    ring.put(activeVersion, key(activeKey));
    if (!previousKeys.isBlank()) {
      try {
        for (String entry : previousKeys.split(",")) {
          String[] parts = entry.split(":", 2);
          int version = Integer.parseInt(parts[0]);
          if (version < 1 || ring.putIfAbsent(version, key(parts[1])) != null)
            throw new IllegalStateException("Duplicate or invalid master key version");
        }
      } catch (IllegalArgumentException | IndexOutOfBoundsException invalid) {
        throw new IllegalArgumentException("Invalid previous master key configuration", invalid);
      }
    }
    this.keys = Map.copyOf(ring);
  }

  public record Encrypted(String ciphertext, int keyVersion) {
    @Override
    public @NonNull String toString() {
      return "Encrypted[keyVersion=" + keyVersion + ", ciphertext=REDACTED]";
    }
  }

  public Encrypted encrypt(String plaintext, String aad) {
    if (plaintext == null || plaintext.isBlank() || plaintext.length() > 8192)
      throw new IllegalArgumentException("Secret must contain 1..8192 characters");
    byte[] clear = plaintext.getBytes(StandardCharsets.UTF_8);
    try {
      byte[] iv = new byte[12];
      random.nextBytes(iv);
      Cipher cipher = cipher(Cipher.ENCRYPT_MODE, activeVersion, iv, aad);
      byte[] encrypted = cipher.doFinal(clear);
      byte[] combined = Arrays.copyOf(iv, iv.length + encrypted.length);
      System.arraycopy(encrypted, 0, combined, iv.length, encrypted.length);
      return new Encrypted(Base64.getEncoder().encodeToString(combined), activeVersion);
    } catch (GeneralSecurityException failure) {
      throw new CryptoOperationException("Secret encryption failed", failure);
    } finally {
      Arrays.fill(clear, (byte) 0);
    }
  }

  public String decrypt(String encrypted, int version, String aad) {
    byte[] clear = null;
    try {
      byte[] combined = Base64.getDecoder().decode(encrypted);
      if (combined.length < 28) throw new IllegalArgumentException();
      clear =
          cipher(Cipher.DECRYPT_MODE, version, Arrays.copyOf(combined, 12), aad)
              .doFinal(combined, 12, combined.length - 12);
      return new String(clear, StandardCharsets.UTF_8);
    } catch (GeneralSecurityException | IllegalArgumentException failure) {
      throw new CryptoOperationException("Secret decryption failed", failure);
    } finally {
      if (clear != null) Arrays.fill(clear, (byte) 0);
    }
  }

  private Cipher cipher(int mode, int version, byte[] iv, String aad)
      throws GeneralSecurityException {
    if (aad == null || aad.isBlank() || !keys.containsKey(version))
      throw new IllegalArgumentException("Invalid key version or additional authenticated data");
    Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
    cipher.init(mode, keys.get(version), new GCMParameterSpec(128, iv));
    cipher.updateAAD(aad.getBytes(StandardCharsets.UTF_8));
    return cipher;
  }

  private static SecretKeySpec key(String encoded) {
    byte[] bytes;
    try {
      bytes = Base64.getDecoder().decode(encoded);
    } catch (IllegalArgumentException invalid) {
      throw new IllegalArgumentException("Invalid master key", invalid);
    }
    try {
      if (bytes.length != 32)
        throw new IllegalArgumentException("Master key must contain 32 bytes");
      return new SecretKeySpec(bytes, "AES");
    } finally {
      Arrays.fill(bytes, (byte) 0);
    }
  }

  public static final class CryptoOperationException extends RuntimeException {
    public CryptoOperationException(String message, Throwable cause) {
      super(message, cause);
    }
  }
}
