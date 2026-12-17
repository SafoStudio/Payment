package com.safostudio.mockpsp;

import com.safostudio.mockpsp.Contracts.Account;
import com.safostudio.mockpsp.Contracts.Delivery;
import com.safostudio.mockpsp.Contracts.Event;
import com.safostudio.mockpsp.Contracts.Operation;
import com.safostudio.mockpsp.Contracts.Provider;
import com.safostudio.mockpsp.Contracts.Provision;
import com.safostudio.mockpsp.Contracts.Rejected;
import com.safostudio.mockpsp.Contracts.Reply;
import com.safostudio.mockpsp.Contracts.Request;
import com.safostudio.mockpsp.Contracts.Scenario;
import com.safostudio.mockpsp.Contracts.Submission;
import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.math.BigDecimal;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

/** A separate simulated PSP book. Atomic snapshots and one process lock survive hub restarts. */
@Component
public class MockStore implements AutoCloseable {
  private static final String NOT_EXECUTED = "NOT_EXECUTED";
  private static final String CUSTOMER_ACTION = "CUSTOMER_ACTION";
  private static final String FINAL_DECLINE = "FINAL_DECLINE";
  private static final long DEFAULT_CHECKOUT_TTL_MS = 900_000L;

  public record State(
      Map<UUID, Account> accounts,
      Map<String, Operation> operations,
      Map<UUID, Delivery> deliveries,
      Map<UUID, Contracts.Report> reports) {
    public State(
        Map<UUID, Account> accounts,
        Map<String, Operation> operations,
        Map<UUID, Delivery> deliveries) {
      this(accounts, operations, deliveries, null);
    }
  }

  private final ObjectMapper json = new ObjectMapper();
  private final Path file;
  private final String publicUrl;
  private final long checkoutTtlMs;
  private final FileChannel lockChannel;
  private final FileLock lock;
  private State state;

  @Autowired
  public MockStore(
      @Value("${mock-psp.data-file}") String file,
      @Value("${mock-psp.public-url}") String publicUrl,
      @Value("${mock-psp.checkout-ttl-ms:900000}") long checkoutTtlMs)
      throws IOException {
    this(Path.of(file), publicUrl, checkoutTtlMs);
  }

  public MockStore(Path file, String publicUrl) throws IOException {
    this(file, publicUrl, DEFAULT_CHECKOUT_TTL_MS);
  }

  private MockStore(Path file, String publicUrl, long checkoutTtlMs) throws IOException {
    if (checkoutTtlMs <= 0 || checkoutTtlMs > DEFAULT_CHECKOUT_TTL_MS)
      throw new IllegalArgumentException("Checkout lifetime must be between 1 and 900000 ms");
    this.file = file.toAbsolutePath().normalize();
    this.publicUrl = localUrl(publicUrl).toString().replaceAll("/$", "");
    this.checkoutTtlMs = checkoutTtlMs;
    Files.createDirectories(this.file.getParent());
    lockChannel =
        FileChannel.open(
            this.file.resolveSibling(this.file.getFileName() + ".lock"),
            StandardOpenOption.CREATE,
            StandardOpenOption.WRITE);
    FileLock acquired;
    try {
      acquired = lockChannel.tryLock();
      if (acquired == null)
        throw new IllegalStateException("Simulator data directory is already in use");
      state =
          Files.exists(this.file)
              ? json.readValue(Files.readAllBytes(this.file), State.class)
              : new State(Map.of(), Map.of(), Map.of());
      if (state == null
          || state.accounts() == null
          || state.operations() == null
          || state.deliveries() == null)
        throw new IllegalStateException("Invalid simulator snapshot");
      retirePayoutDeliveries();
    } catch (RuntimeException | IOException failure) {
      lockChannel.close();
      throw new IllegalStateException("Cannot open simulator snapshot or process lock");
    }
    lock = acquired;
  }

  public synchronized void provision(String provider, Provision input) {
    Provider.find(provider);
    if (input.accountId() == null
        || input.apiKey() == null
        || input.apiKey().length() < 16
        || input.apiKey().length() > 255
        || input.webhookSecret() == null
        || input.webhookSecret().length() < 32
        || input.webhookSecret().length() > 255)
      throw new Rejected(400, "INVALID_ACCOUNT_CREDENTIALS");
    if (input.webhookUrl() != null) localUrl(input.webhookUrl());
    var previous = state.accounts().get(input.accountId());
    if (previous != null && !previous.provider().equals(provider))
      throw new Rejected(409, "ACCOUNT_PROVIDER_IMMUTABLE");
    var accounts = new HashMap<>(state.accounts());
    accounts.put(
        input.accountId(),
        new Account(
            input.accountId(),
            provider,
            hash(input.apiKey()),
            input.webhookSecret(),
            input.webhookUrl()));
    save(new State(accounts, state.operations(), state.deliveries()));
  }

  public synchronized Account authenticate(String provider, UUID accountId, String key) {
    Provider.find(provider);
    var account = state.accounts().get(accountId);
    if (account == null
        || !account.provider().equals(provider)
        || key == null
        || key.length() > 255
        || !MessageDigest.isEqual(
            account.apiKeyHash().getBytes(StandardCharsets.US_ASCII),
            hash(key).getBytes(StandardCharsets.US_ASCII)))
      throw new Rejected(401, "INVALID_ACCOUNT_AUTHENTICATION");
    return account;
  }

  public synchronized Submission submit(Account account, Request request, long now) {
    requireCurrent(account);
    if (request.method() == null
        || !(request.kind().equals("PAYOUT")
            ? request.method().equals("BANK_TRANSFER")
            : Provider.find(account.provider()).methods.contains(request.method())))
      throw new Rejected(400, "UNSUPPORTED_METHOD");
    if (request.kind().equals("PAYOUT")
        && !request
            .metadata()
            .getOrDefault("beneficiaryReference", "")
            .matches("^mock-bank:[A-Za-z0-9_-]{3,160}$"))
      throw new Rejected(400, "VERIFIED_MOCK_BENEFICIARY_REQUIRED");
    String key = key(account.id(), request.operationId());
    var existing = state.operations().get(key);
    if (existing != null) {
      if (!existing.request().equals(request)) throw new Rejected(409, "IDEMPOTENCY_CONFLICT");
      return new Submission(reply(expireCheckout(account, existing, now)), false, false);
    }
    if (request.scenario() == Scenario.TRANSIENT_BEFORE_ACCEPT
        || request.scenario() == Scenario.RATE_LIMIT) return new Submission(null, false, true);
    if (request.scenario() == Scenario.FENCED_NON_EXECUTION) {
      if (!request.kind().equals("SALE") || request.originalReference() != null)
        throw new Rejected(400, "FENCED_NON_EXECUTION_REQUIRES_SALE");
      // Reserve this account/key permanently before returning. Even a delayed submit cannot charge
      // it.
      var rejected =
          new Operation(
              account.id(), request, null, NOT_EXECUTED, "MOCK_KEY_FENCED", null, now, 0, 0);
      var operations = new HashMap<>(state.operations());
      operations.put(key, rejected);
      save(new State(state.accounts(), operations, state.deliveries()));
      return new Submission(reply(rejected), false, false);
    }
    if (request.kind().equals("REFUND")) requireRefundCapacity(account, request);
    else if (request.originalReference() != null)
      throw new Rejected(400, "UNEXPECTED_ORIGINAL_REFERENCE");
    if (request.kind().equals("PAYOUT")) {
      BigDecimal available = BigDecimal.ZERO;
      for (var prior : state.operations().values()) {
        if (!prior.accountId().equals(account.id())
            || !prior.request().currency().equals(request.currency())
            || prior.outcome().equals("FINAL_DECLINE"))
          continue;
        var value = new BigDecimal(prior.request().amount());
        if (prior.request().kind().equals("SALE")) {
          if (prior.outcome().equals("CONFIRMED_SUCCESS")) available = available.add(value);
        } else available = available.subtract(value);
      }
      if (available.compareTo(new BigDecimal(request.amount())) < 0)
        throw new Rejected(409, "INSUFFICIENT_PROVIDER_LIQUIDITY");
    }
    String outcome =
        switch (request.scenario()) {
          case DECLINE -> FINAL_DECLINE;
          case PENDING, PENDING_MANUAL, OUT_OF_ORDER -> "PENDING";
          case CUSTOMER_ACTION -> CUSTOMER_ACTION;
          default -> "CONFIRMED_SUCCESS";
        };
    String reference =
        account.provider()
            + "-"
            + request.kind().toLowerCase(java.util.Locale.ROOT)
            + "-"
            + UUID.randomUUID();
    long completeAt =
        switch (outcome) {
          case CUSTOMER_ACTION -> now + checkoutTtlMs;
          case "PENDING" -> request.scenario() == Scenario.PENDING_MANUAL ? 0 : now + 2000;
          default -> 0;
        };
    var operation =
        new Operation(
            account.id(),
            request,
            reference,
            outcome,
            outcome.equals(FINAL_DECLINE) ? "MOCK_DECLINED" : null,
            outcome.equals(CUSTOMER_ACTION) ? UUID.randomUUID() : null,
            now,
            completeAt,
            request.scenario() == Scenario.STATUS_LAG ? 2 : 0);
    var operations = new HashMap<>(state.operations());
    operations.put(key, operation);
    var deliveries = new HashMap<>(state.deliveries());
    if (request.scenario() != Scenario.LOST_CALLBACK) enqueue(account, operation, deliveries, now);
    save(new State(state.accounts(), operations, deliveries));
    return new Submission(
        request.scenario() == Scenario.STATUS_LAG ? pendingReply(operation) : reply(operation),
        request.scenario() == Scenario.TIMEOUT_AFTER_ACCEPT,
        false);
  }

  public synchronized Reply status(Account account, UUID operationId, long now) {
    requireCurrent(account);
    var operation = state.operations().get(key(account.id(), operationId));
    if (operation != null) operation = expireCheckout(account, operation, now);
    if (operation != null && operation.staleReadsRemaining() > 0) {
      var operations = new HashMap<>(state.operations());
      operations.put(
          key(account.id(), operationId),
          new Operation(
              operation.accountId(),
              operation.request(),
              operation.reference(),
              operation.outcome(),
              operation.code(),
              operation.checkoutToken(),
              operation.createdAt(),
              operation.completeAt(),
              operation.staleReadsRemaining() - 1));
      save(new State(state.accounts(), operations, state.deliveries()));
      return pendingReply(operation);
    }
    // Absence cannot exclude a still-in-flight submit. Never manufacture NOT_EXECUTED.
    return operation == null
        ? new Reply(
            operationId, null, "UNKNOWN", "MOCK_OPERATION_NOT_FOUND", null, null, null, null)
        : reply(operation);
  }

  public synchronized Contracts.ReportPage report(
      Account account, long from, long until, UUID reportId, int offset, int limit) {
    requireCurrent(account);
    if (from < 0
        || until <= from
        || until > System.currentTimeMillis()
        || limit < 1
        || limit > 500
        || offset < 0) throw new Rejected(400, "INVALID_REPORT_RANGE");
    var reports =
        new HashMap<>(state.reports() == null ? Map.<UUID, Contracts.Report>of() : state.reports());
    var report = reports.get(reportId);
    if (report == null) {
      if (offset != 0) throw new Rejected(404, "REPORT_NOT_FOUND");
      var lines =
          state.operations().values().stream()
              .filter(
                  o ->
                      o.accountId().equals(account.id())
                          && !o.outcome().equals(NOT_EXECUTED)
                          && o.createdAt() >= from
                          && o.createdAt() < until)
              .sorted(java.util.Comparator.comparing(o -> o.request().operationId()))
              .map(
                  o ->
                      new Contracts.ReportLine(
                          o.request().operationId(),
                          o.request().kind(),
                          o.reference(),
                          o.outcome(),
                          o.request().amount(),
                          o.request().currency(),
                          "0",
                          o.request().amount(),
                          o.createdAt()))
              .toList();
      report = new Contracts.Report(reportId, account.id(), from, until, lines);
      reports.put(reportId, report);
      save(new State(state.accounts(), state.operations(), state.deliveries(), reports));
    }
    if (!report.accountId().equals(account.id())
        || report.from() != from
        || report.until() != until) throw new Rejected(409, "REPORT_SCOPE_CONFLICT");
    if (offset > report.lines().size()) throw new Rejected(400, "INVALID_REPORT_OFFSET");
    return new Contracts.ReportPage(
        reportId,
        account.id(),
        from,
        until,
        report.lines().size(),
        offset,
        report.lines().subList(offset, Math.min(offset + limit, report.lines().size())));
  }

  public synchronized Reply complete(Account account, UUID id, boolean success, long now) {
    requireCurrent(account);
    var operation = state.operations().get(key(account.id(), id));
    if (operation == null) throw new Rejected(404, "UNKNOWN_OPERATION");
    return completeOperation(account, operation, success, now);
  }

  public synchronized Operation checkout(UUID token, long now) {
    var operation =
        state.operations().values().stream()
            .filter(o -> token.equals(o.checkoutToken()))
            .findFirst()
            .orElseThrow(() -> new Rejected(404, "CHECKOUT_UNAVAILABLE"));
    if (now >= checkoutDeadline(operation)) {
      expireCheckout(state.accounts().get(operation.accountId()), operation, now);
      throw new Rejected(404, "CHECKOUT_UNAVAILABLE");
    }
    return operation;
  }

  public synchronized Reply completeCheckout(UUID token, boolean success, long now) {
    var operation = checkout(token, now);
    return completeOperation(state.accounts().get(operation.accountId()), operation, success, now);
  }

  private Reply completeOperation(Account account, Operation old, boolean success, long now) {
    old = expireCheckout(account, old, now);
    if (old.outcome().equals(NOT_EXECUTED)) throw new Rejected(409, "FINAL_OUTCOME_IMMUTABLE");
    String outcome = success ? "CONFIRMED_SUCCESS" : FINAL_DECLINE;
    if (Set.of("CONFIRMED_SUCCESS", FINAL_DECLINE).contains(old.outcome())) {
      if (!old.outcome().equals(outcome)) throw new Rejected(409, "FINAL_OUTCOME_IMMUTABLE");
      return reply(old);
    }
    return reply(recordOutcome(account, old, outcome, success ? null : "MOCK_DECLINED", now));
  }

  private static long checkoutDeadline(Operation operation) {
    return operation.completeAt() > 0
        ? operation.completeAt()
        : operation.createdAt() + DEFAULT_CHECKOUT_TTL_MS;
  }

  private static boolean checkoutExpired(Operation operation, long now) {
    return CUSTOMER_ACTION.equals(operation.outcome()) && now >= checkoutDeadline(operation);
  }

  private Operation expireCheckout(Account account, Operation operation, long now) {
    return checkoutExpired(operation, now)
        ? recordOutcome(account, operation, FINAL_DECLINE, "MOCK_CHECKOUT_EXPIRED", now)
        : operation;
  }

  private Operation recordOutcome(
      Account account, Operation old, String outcome, String code, long now) {
    var operation =
        new Operation(
            old.accountId(),
            old.request(),
            old.reference(),
            outcome,
            code,
            old.checkoutToken(),
            old.createdAt(),
            old.checkoutToken() == null ? 0 : checkoutDeadline(old),
            0);
    var operations = new HashMap<>(state.operations());
    operations.put(key(old.accountId(), old.request().operationId()), operation);
    var deliveries = new HashMap<>(state.deliveries());
    enqueue(account, operation, deliveries, now);
    save(new State(state.accounts(), operations, deliveries));
    return operation;
  }

  public synchronized void advance(long now) {
    var due =
        state.operations().values().stream()
            .filter(
                o ->
                    checkoutExpired(o, now)
                        || ("PENDING".equals(o.outcome())
                            && o.completeAt() > 0
                            && o.completeAt() <= now))
            .toList();
    for (var operation : due) {
      var account = state.accounts().get(operation.accountId());
      if (CUSTOMER_ACTION.equals(operation.outcome())) expireCheckout(account, operation, now);
      else completeOperation(account, operation, true, now);
    }
  }

  public synchronized Delivery claimDelivery(long now) {
    var due =
        state.deliveries().values().stream()
            .filter(d -> !d.delivered() && !d.dead() && d.nextAttemptAt() <= now)
            .sorted(
                java.util.Comparator.comparingLong(Delivery::nextAttemptAt)
                    .thenComparing(d -> d.id().toString()))
            .findFirst();
    if (due.isEmpty()) return null;
    var old = due.get();
    if (old.attempts() >= 12) {
      var deliveries = new HashMap<>(state.deliveries());
      deliveries.put(
          old.id(),
          new Delivery(
              old.id(),
              old.accountId(),
              old.body(),
              old.attempts(),
              old.nextAttemptAt(),
              false,
              true));
      save(new State(state.accounts(), state.operations(), deliveries));
      return null;
    }
    var claimed =
        new Delivery(
            old.id(), old.accountId(), old.body(), old.attempts() + 1, now + 15000, false, false);
    var deliveries = new HashMap<>(state.deliveries());
    deliveries.put(claimed.id(), claimed);
    save(new State(state.accounts(), state.operations(), deliveries));
    return claimed;
  }

  public synchronized void deliveryResult(Delivery claim, boolean success, long now) {
    var current = state.deliveries().get(claim.id());
    if (current == null
        || current.attempts() != claim.attempts()
        || current.delivered()
        || current.dead()) return;
    var deliveries = new HashMap<>(state.deliveries());
    deliveries.put(
        current.id(),
        new Delivery(
            current.id(),
            current.accountId(),
            current.body(),
            current.attempts(),
            now + Math.min(60000, 1000L * (1L << Math.min(6, current.attempts()))),
            success,
            !success && current.attempts() >= 12));
    save(new State(state.accounts(), state.operations(), deliveries));
  }

  public synchronized Account deliveryAccount(UUID account) {
    return state.accounts().get(account);
  }

  public synchronized List<Reply> operations(Account account, long now) {
    requireCurrent(account);
    var operations =
        state.operations().values().stream()
            .filter(o -> o.accountId().equals(account.id()))
            .toList();
    return operations.stream().map(o -> reply(expireCheckout(account, o, now))).toList();
  }

  public synchronized List<Map<String, Object>> deliveries(Account account) {
    requireCurrent(account);
    return state.deliveries().values().stream()
        .filter(d -> d.accountId().equals(account.id()))
        .map(
            d ->
                Map.<String, Object>of(
                    "id",
                    d.id(),
                    "attempts",
                    d.attempts(),
                    "delivered",
                    d.delivered(),
                    "dead",
                    d.dead()))
        .toList();
  }

  public synchronized void redeliver(Account account, UUID deliveryId, long now) {
    requireCurrent(account);
    var old = state.deliveries().get(deliveryId);
    if (old == null || !old.accountId().equals(account.id()))
      throw new Rejected(404, "UNKNOWN_DELIVERY");
    if (isPayoutDelivery(old)) throw new Rejected(409, "PAYOUT_QUERY_ONLY");
    var deliveries = new HashMap<>(state.deliveries());
    // Same provider event ID and exact original body, a new delivery attempt identity.
    var next = new Delivery(UUID.randomUUID(), old.accountId(), old.body(), 0, now, false, false);
    deliveries.put(next.id(), next);
    save(new State(state.accounts(), state.operations(), deliveries));
  }

  private void requireRefundCapacity(Account account, Request request) {
    var original =
        state.operations().values().stream()
            .filter(o -> o.accountId().equals(account.id()))
            .filter(
                o ->
                    o.reference() != null
                        && o.reference().equals(request.originalReference())
                        && o.request().kind().equals("SALE"))
            .findFirst()
            .orElseThrow(() -> new Rejected(409, "ORIGINAL_CHARGE_UNAVAILABLE"));
    if (!original.outcome().equals("CONFIRMED_SUCCESS")
        || !original.request().currency().equals(request.currency())
        || !original.request().method().equals(request.method())
        || !original.request().metadata().equals(request.metadata()))
      throw new Rejected(409, "ORIGINAL_CHARGE_MISMATCH");
    var held =
        state.operations().values().stream()
            .filter(o -> o.accountId().equals(account.id()))
            .filter(
                o ->
                    o.request().kind().equals("REFUND")
                        && request.originalReference().equals(o.request().originalReference()))
            .filter(o -> !o.outcome().equals("FINAL_DECLINE"))
            .map(o -> new BigDecimal(o.request().amount()))
            .reduce(BigDecimal.ZERO, BigDecimal::add);
    if (held.add(new BigDecimal(request.amount()))
            .compareTo(new BigDecimal(original.request().amount()))
        > 0) throw new Rejected(409, "REFUND_CAPACITY_EXCEEDED");
  }

  private void enqueue(
      Account account, Operation operation, Map<UUID, Delivery> deliveries, long now) {
    if (account.webhookUrl() == null || "PAYOUT".equals(operation.request().kind())) return;
    String body = eventBody(account, operation);
    long due = now;
    if (operation.request().scenario() == Scenario.OUT_OF_ORDER
        && operation.outcome().equals("CONFIRMED_SUCCESS"))
      due = Math.min(now, operation.createdAt() + 2000);
    if (operation.request().scenario() == Scenario.OUT_OF_ORDER
        && operation.outcome().equals("PENDING")) due = now + 4000;
    var delivery = new Delivery(UUID.randomUUID(), account.id(), body, 0, due, false, false);
    deliveries.put(delivery.id(), delivery);
    var scenario = operation.request().scenario();
    if (scenario == Scenario.DUPLICATE_CALLBACK
        || scenario == Scenario.DUPLICATE_CALLBACK_NEW_EVENT_ID) {
      String duplicateBody =
          scenario == Scenario.DUPLICATE_CALLBACK ? body : eventBody(account, operation);
      var duplicate =
          new Delivery(UUID.randomUUID(), account.id(), duplicateBody, 0, due + 1000, false, false);
      deliveries.put(duplicate.id(), duplicate);
    }
  }

  private String eventBody(Account account, Operation operation) {
    return json.writeValueAsString(
        new Event(
            UUID.randomUUID().toString(),
            account.id(),
            account.provider(),
            operation.request().operationId(),
            operation.request().kind(),
            operation.reference(),
            operation.outcome(),
            operation.code(),
            operation.request().amount(),
            operation.request().currency()));
  }

  private boolean isPayoutDelivery(Delivery delivery) {
    return "PAYOUT".equals(json.readTree(delivery.body()).path("kind").asString());
  }

  private void retirePayoutDeliveries() {
    var pending =
        state.deliveries().values().stream()
            .filter(d -> !d.delivered() && !d.dead() && isPayoutDelivery(d))
            .toList();
    if (pending.isEmpty()) return;
    var deliveries = new HashMap<>(state.deliveries());
    for (var delivery : pending) {
      deliveries.put(
          delivery.id(),
          new Delivery(
              delivery.id(),
              delivery.accountId(),
              delivery.body(),
              delivery.attempts(),
              delivery.nextAttemptAt(),
              false,
              true));
    }
    save(new State(state.accounts(), state.operations(), deliveries));
  }

  private Reply reply(Operation o) {
    return new Reply(
        o.request().operationId(),
        o.reference(),
        o.outcome(),
        o.code(),
        o.request().amount(),
        o.request().currency(),
        o.request().kind(),
        o.outcome().equals(CUSTOMER_ACTION) ? publicUrl + "/checkout/" + o.checkoutToken() : null);
  }

  private Reply pendingReply(Operation o) {
    return new Reply(
        o.request().operationId(),
        o.reference(),
        "PENDING",
        null,
        o.request().amount(),
        o.request().currency(),
        o.request().kind(),
        null);
  }

  private void save(State next) {
    if (next.reports() == null)
      next =
          new State(
              next.accounts(),
              next.operations(),
              next.deliveries(),
              state == null || state.reports() == null ? Map.of() : state.reports());
    Path temporary = null;
    try {
      byte[] bytes = json.writeValueAsBytes(next);
      temporary = Files.createTempFile(file.getParent(), "snapshot-", ".tmp");
      try (var channel = FileChannel.open(temporary, StandardOpenOption.WRITE)) {
        var buffer = ByteBuffer.wrap(bytes);
        while (buffer.hasRemaining()) channel.write(buffer);
        channel.force(true);
      }
      Files.move(
          temporary, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
      state = next;
    } catch (IOException | RuntimeException failure) {
      throw new IllegalStateException("Simulator snapshot commit failed");
    } finally {
      if (temporary != null)
        try {
          Files.deleteIfExists(temporary);
        } catch (IOException ignored) {
          /* Uncommitted temp only. */
        }
    }
  }

  public static URI localUrl(String value) {
    try {
      var uri = URI.create(value);
      if (!"http".equals(uri.getScheme())
          || !Set.of("localhost", "127.0.0.1", "[::1]", "::1").contains(uri.getHost())
          || uri.getRawUserInfo() != null
          || uri.getRawFragment() != null
          || uri.getRawQuery() != null) throw new IllegalArgumentException();
      return uri;
    } catch (RuntimeException invalid) {
      throw new Rejected(400, "LOOPBACK_HTTP_URL_REQUIRED");
    }
  }

  private static String key(UUID account, UUID operation) {
    return account + "/" + operation;
  }

  private void requireCurrent(Account account) {
    if (account == null || !account.equals(state.accounts().get(account.id())))
      throw new Rejected(401, "ACCOUNT_AUTHENTICATION_CHANGED");
  }

  public static String hash(String value) {
    try {
      return HexFormat.of()
          .formatHex(
              MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
    } catch (java.security.NoSuchAlgorithmException impossible) {
      throw new IllegalStateException("SHA-256 unavailable");
    }
  }

  @Override
  @PreDestroy
  public synchronized void close() throws IOException {
    if (lock.isValid()) lock.release();
    if (lockChannel.isOpen()) lockChannel.close();
  }
}
