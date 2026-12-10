package com.safostudio.payment.shared.rls;

import com.safostudio.payment.shared.security.ExecutionContext;
import com.safostudio.payment.shared.security.ExecutionContexts;
import java.sql.Array;
import java.sql.Blob;
import java.sql.CallableStatement;
import java.sql.Clob;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.NClob;
import java.sql.PreparedStatement;
import java.sql.SQLClientInfoException;
import java.sql.SQLException;
import java.sql.SQLWarning;
import java.sql.SQLXML;
import java.sql.Savepoint;
import java.sql.Statement;
import java.sql.Struct;
import java.time.Instant;
import java.util.Map;
import java.util.Objects;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.Executor;
import lombok.extern.slf4j.Slf4j;

/** Installs a server-resolved immutable context once per transaction. No membership lookups. */
@Slf4j
final class RlsConnection implements Connection {

  private static final tools.jackson.databind.ObjectMapper JSON =
      new tools.jackson.databind.ObjectMapper();

  private static final String SQL_SET_CONTEXT =
      "SELECT set_config('app.current_user_id', ?, true), "
          + "set_config('app.current_email', ?, true), set_config('app.organization_id', ?, true), "
          + "set_config('app.scope', ?, true), set_config('app.environment', ?, true), "
          + "set_config('app.actor_kind', ?, true), set_config('app.correlation_id', ?, true), "
          + "set_config('app.platform_entity_id', ?, true), set_config('app.actor_id', ?, true), "
          + "set_config('app.permissions', ?, true), set_config('app.authentication_version', ?, true), "
          + "set_config('app.authorization_version', ?, true), set_config('app.service_grant_id', ?, true), "
          + "set_config('app.authenticated_at', ?, true), set_config('app.automation_run_id', ?, true), "
          + "set_config('app.initiated_by', ?, true), set_config('app.automation_source', ?, true)";

  private final Connection delegate;
  private ExecutionContext cachedContext;
  private boolean contextResolved;

  RlsConnection(Connection delegate) {
    this.delegate = delegate;
  }

  private void ensureRlsContext() throws SQLException {
    if (delegate.getAutoCommit())
      throw new SQLException("Scoped SQL requires an explicit transaction");
    var context = ExecutionContexts.current();
    if (contextResolved) {
      if (!Objects.equals(context, cachedContext))
        throw new SQLException("Execution scope cannot change inside a transaction");
      return;
    }
    try (PreparedStatement ps = delegate.prepareStatement(SQL_SET_CONTEXT)) {
      bindContext(ps, context);
      ps.execute();
    }
    cachedContext = context;
    contextResolved = true;
  }

  /**
   * Binds all {@code set_config} parameters. {@code null} context binds empty strings / defaults.
   */
  private static void bindContext(PreparedStatement ps, ExecutionContext context)
      throws SQLException {
    if (context == null) {
      bindEmpty(ps);
      ps.setString(10, "[]");
      return;
    }
    ps.setString(
        1, uuidOrEmpty(context.actor() == ExecutionContext.Actor.USER ? context.actorId() : null));
    ps.setString(2, strOrEmpty(context.actorEmail()));
    ps.setString(3, uuidOrEmpty(context.organizationId()));
    ps.setString(4, context.scope().name());
    ps.setString(5, context.environment() == null ? "" : context.environment().name());
    ps.setString(6, context.actor().name());
    ps.setString(7, strOrEmpty(context.correlationId()));
    ps.setString(8, uuidOrEmpty(context.platformEntityId()));
    ps.setString(9, uuidOrEmpty(context.actorId()));
    ps.setString(10, JSON.writeValueAsString(context.permissions()));
    ps.setString(11, Long.toString(context.authenticationVersion()));
    ps.setString(12, Long.toString(context.authorizationVersion()));
    ps.setString(13, uuidOrEmpty(context.serviceGrantId()));
    ps.setString(14, instantOrEmpty(context.authenticatedAt()));
    ps.setString(15, uuidOrEmpty(context.automationRunId()));
    ps.setString(16, uuidOrEmpty(context.initiatedBy()));
    ps.setString(17, context.automationSource() == null ? "" : context.automationSource().name());
  }

  private static void bindEmpty(PreparedStatement ps) throws SQLException {
    for (int i = 1; i <= 17; i++) {
      ps.setString(i, "");
    }
  }

  private static String strOrEmpty(String value) {
    return value == null ? "" : value;
  }

  private static String uuidOrEmpty(UUID value) {
    return value == null ? "" : value.toString();
  }

  private static String instantOrEmpty(Instant value) {
    return value == null ? "" : value.toString();
  }

  private void resetContextCache() {
    cachedContext = null;
    contextResolved = false;
  }

  @Override
  public PreparedStatement prepareStatement(String sql) throws SQLException {
    ensureRlsContext();
    return delegate.prepareStatement(sql);
  }

  @Override
  public PreparedStatement prepareStatement(String sql, int resultSetType, int resultSetConcurrency)
      throws SQLException {
    ensureRlsContext();
    return delegate.prepareStatement(sql, resultSetType, resultSetConcurrency);
  }

  @Override
  public PreparedStatement prepareStatement(
      String sql, int resultSetType, int resultSetConcurrency, int resultSetHoldability)
      throws SQLException {
    ensureRlsContext();
    return delegate.prepareStatement(
        sql, resultSetType, resultSetConcurrency, resultSetHoldability);
  }

  @Override
  public PreparedStatement prepareStatement(String sql, int autoGeneratedKeys) throws SQLException {
    ensureRlsContext();
    return delegate.prepareStatement(sql, autoGeneratedKeys);
  }

  @Override
  public PreparedStatement prepareStatement(String sql, int[] columnIndexes) throws SQLException {
    ensureRlsContext();
    return delegate.prepareStatement(sql, columnIndexes);
  }

  @Override
  public PreparedStatement prepareStatement(String sql, String[] columnNames) throws SQLException {
    ensureRlsContext();
    return delegate.prepareStatement(sql, columnNames);
  }

  @Override
  public Statement createStatement() throws SQLException {
    ensureRlsContext();
    return delegate.createStatement();
  }

  @Override
  public Statement createStatement(int resultSetType, int resultSetConcurrency)
      throws SQLException {
    ensureRlsContext();
    return delegate.createStatement(resultSetType, resultSetConcurrency);
  }

  @Override
  public Statement createStatement(
      int resultSetType, int resultSetConcurrency, int resultSetHoldability) throws SQLException {
    ensureRlsContext();
    return delegate.createStatement(resultSetType, resultSetConcurrency, resultSetHoldability);
  }

  @Override
  public CallableStatement prepareCall(String sql) throws SQLException {
    ensureRlsContext();
    return delegate.prepareCall(sql);
  }

  @Override
  public CallableStatement prepareCall(String sql, int resultSetType, int resultSetConcurrency)
      throws SQLException {
    ensureRlsContext();
    return delegate.prepareCall(sql, resultSetType, resultSetConcurrency);
  }

  @Override
  public CallableStatement prepareCall(
      String sql, int resultSetType, int resultSetConcurrency, int resultSetHoldability)
      throws SQLException {
    ensureRlsContext();
    return delegate.prepareCall(sql, resultSetType, resultSetConcurrency, resultSetHoldability);
  }

  @Override
  public Savepoint setSavepoint() throws SQLException {
    ensureRlsContext();
    return delegate.setSavepoint();
  }

  @Override
  public Savepoint setSavepoint(String name) throws SQLException {
    ensureRlsContext();
    return delegate.setSavepoint(name);
  }

  @Override
  public void commit() throws SQLException {
    log.debug("RLS commit");
    try {
      delegate.commit();
    } finally {
      resetContextCache();
    }
  }

  @Override
  public void rollback() throws SQLException {
    log.debug("RLS rollback");
    try {
      delegate.rollback();
    } finally {
      resetContextCache();
    }
  }

  @Override
  public void rollback(Savepoint savepoint) throws SQLException {
    log.debug("RLS rollback(savepoint={})", savepoint);
    delegate.rollback(savepoint);
  }

  @Override
  public String nativeSQL(String sql) throws SQLException {
    return delegate.nativeSQL(sql);
  }

  @Override
  public void close() throws SQLException {
    delegate.close();
  }

  @Override
  public boolean isClosed() throws SQLException {
    return delegate.isClosed();
  }

  @Override
  public boolean isValid(int timeout) throws SQLException {
    return delegate.isValid(timeout);
  }

  @Override
  public void setAutoCommit(boolean autoCommit) throws SQLException {
    if (delegate.getAutoCommit() != autoCommit) resetContextCache();
    delegate.setAutoCommit(autoCommit);
  }

  @Override
  public boolean getAutoCommit() throws SQLException {
    return delegate.getAutoCommit();
  }

  @Override
  public DatabaseMetaData getMetaData() throws SQLException {
    return delegate.getMetaData();
  }

  @Override
  public void setReadOnly(boolean readOnly) throws SQLException {
    delegate.setReadOnly(readOnly);
  }

  @Override
  public boolean isReadOnly() throws SQLException {
    return delegate.isReadOnly();
  }

  @Override
  public void setCatalog(String catalog) throws SQLException {
    delegate.setCatalog(catalog);
  }

  @Override
  public String getCatalog() throws SQLException {
    return delegate.getCatalog();
  }

  @Override
  public void setTransactionIsolation(int level) throws SQLException {
    delegate.setTransactionIsolation(level);
  }

  @Override
  public int getTransactionIsolation() throws SQLException {
    return delegate.getTransactionIsolation();
  }

  @Override
  public SQLWarning getWarnings() throws SQLException {
    return delegate.getWarnings();
  }

  @Override
  public void clearWarnings() throws SQLException {
    delegate.clearWarnings();
  }

  @Override
  public void releaseSavepoint(Savepoint savepoint) throws SQLException {
    delegate.releaseSavepoint(savepoint);
  }

  @Override
  public Map<String, Class<?>> getTypeMap() throws SQLException {
    return delegate.getTypeMap();
  }

  @Override
  public void setTypeMap(Map<String, Class<?>> map) throws SQLException {
    delegate.setTypeMap(map);
  }

  @Override
  public void setHoldability(int holdability) throws SQLException {
    delegate.setHoldability(holdability);
  }

  @Override
  public int getHoldability() throws SQLException {
    return delegate.getHoldability();
  }

  @Override
  public Clob createClob() throws SQLException {
    return delegate.createClob();
  }

  @Override
  public Blob createBlob() throws SQLException {
    return delegate.createBlob();
  }

  @Override
  public NClob createNClob() throws SQLException {
    return delegate.createNClob();
  }

  @Override
  public SQLXML createSQLXML() throws SQLException {
    return delegate.createSQLXML();
  }

  @Override
  public void setClientInfo(String name, String value) throws SQLClientInfoException {
    delegate.setClientInfo(name, value);
  }

  @Override
  public void setClientInfo(Properties properties) throws SQLClientInfoException {
    delegate.setClientInfo(properties);
  }

  @Override
  public String getClientInfo(String name) throws SQLException {
    return delegate.getClientInfo(name);
  }

  @Override
  public Properties getClientInfo() throws SQLException {
    return delegate.getClientInfo();
  }

  @Override
  public Array createArrayOf(String typeName, Object[] elements) throws SQLException {
    return delegate.createArrayOf(typeName, elements);
  }

  @Override
  public Struct createStruct(String typeName, Object[] attributes) throws SQLException {
    return delegate.createStruct(typeName, attributes);
  }

  @Override
  public void setSchema(String schema) throws SQLException {
    delegate.setSchema(schema);
  }

  @Override
  public String getSchema() throws SQLException {
    return delegate.getSchema();
  }

  @Override
  public void abort(Executor executor) throws SQLException {
    delegate.abort(executor);
  }

  @Override
  public void setNetworkTimeout(Executor executor, int milliseconds) throws SQLException {
    delegate.setNetworkTimeout(executor, milliseconds);
  }

  @Override
  public int getNetworkTimeout() throws SQLException {
    return delegate.getNetworkTimeout();
  }

  @Override
  public <T> T unwrap(Class<T> iface) throws SQLException {
    if (iface.isInstance(this)) {
      return iface.cast(this);
    }
    return delegate.unwrap(iface);
  }

  @Override
  public boolean isWrapperFor(Class<?> iface) throws SQLException {
    return iface.isInstance(this) || delegate.isWrapperFor(iface);
  }
}
