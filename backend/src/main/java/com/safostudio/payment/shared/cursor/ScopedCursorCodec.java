package com.safostudio.payment.shared.cursor;

import com.safostudio.payment.shared.exception.BusinessException;
import com.safostudio.payment.shared.security.DataScope;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;
import java.util.UUID;

public final class ScopedCursorCodec {
  private ScopedCursorCodec() {}

  public static String encode(String resource, Instant createdAt, UUID id) {
    var scope = DataScope.current();
    String raw =
        scope.kind()
            + "|"
            + scope.id()
            + "|"
            + scope.environment()
            + "|"
            + resource
            + "|"
            + createdAt
            + "|"
            + id;
    return Base64.getUrlEncoder()
        .withoutPadding()
        .encodeToString(raw.getBytes(StandardCharsets.UTF_8));
  }

  public static DataScope.Cursor decode(String resource, String value) {
    if (value == null) return null;
    if (value.length() > 1024) throw BusinessException.validationError("Invalid cursor");
    try {
      String[] parts =
          new String(Base64.getUrlDecoder().decode(value), StandardCharsets.UTF_8).split("\\|", -1);
      var scope = DataScope.current();
      if (parts.length != 6
          || !parts[0].equals(scope.kind().name())
          || !parts[1].equals(scope.id().toString())
          || !parts[2].equals(scope.environment().name())
          || !parts[3].equals(resource)) throw new IllegalArgumentException();
      return new DataScope.Cursor(
          scope, resource, Instant.parse(parts[4]), UUID.fromString(parts[5]));
    } catch (RuntimeException invalid) {
      throw BusinessException.validationError("Invalid cursor");
    }
  }
}
