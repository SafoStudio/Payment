package com.safostudio.payment.shared.rls;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.safostudio.payment.shared.security.ExecutionContext;
import com.safostudio.payment.shared.security.ExecutionContexts;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.time.Instant;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class RlsConnectionTest {
  private Connection delegate;
  private PreparedStatement statement;
  private RlsConnection connection;

  @BeforeEach
  void connection() throws SQLException {
    delegate = mock(Connection.class);
    statement = mock(PreparedStatement.class);
    when(delegate.prepareStatement(anyString())).thenReturn(statement);
    connection = new RlsConnection(delegate);
  }

  @Test
  void cannotSwitchScopeAfterSqlOrAfterRollbackToSavepoint() throws Exception {
    var a = tenant();
    var b = tenant();
    ExecutionContexts.callChecked(
        a,
        () -> {
          connection.prepareStatement("SELECT 1");
          var savepoint = connection.setSavepoint();
          connection.rollback(savepoint);
          assertThrows(
              SQLException.class,
              () ->
                  ExecutionContexts.callChecked(b, () -> connection.prepareStatement("SELECT 1")));
          connection.prepareStatement("SELECT 1");
          return null;
        });
  }

  @Test
  void commitAndFullRollbackAllowNextTransactionToInstallDifferentScope() throws Exception {
    var a = tenant();
    var b = tenant();
    ExecutionContexts.callChecked(a, () -> connection.prepareStatement("SELECT 1"));
    connection.commit();
    ExecutionContexts.callChecked(b, () -> connection.prepareStatement("SELECT 1"));
    connection.rollback();
    connection.prepareStatement("SELECT 1");
    // The last transaction explicitly clears every GUC instead of retaining the previous tenant.
    verify(statement, times(1)).setString(3, a.organizationId().toString());
    verify(statement, times(1)).setString(3, b.organizationId().toString());
    verify(statement, times(1)).setString(3, "");
    verify(statement, times(2)).setString(2, "identity@example.test");
  }

  @Test
  void rejectsAutocommitBeforeAnyScopedSql() throws SQLException {
    when(delegate.getAutoCommit()).thenReturn(true);
    assertThrows(SQLException.class, () -> connection.prepareStatement("SELECT 1"));
  }

  private static ExecutionContext tenant() {
    return new ExecutionContext(
        ExecutionContext.Scope.ORGANIZATION,
        ExecutionContext.Actor.USER,
        UUID.randomUUID(),
        "identity@example.test",
        0,
        UUID.randomUUID(),
        null,
        ExecutionContext.Environment.SANDBOX,
        Set.of("org:organization:read"),
        0,
        UUID.randomUUID().toString(),
        null,
        null,
        null,
        null,
        Instant.now());
  }
}
