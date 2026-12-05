package com.safostudio.payment.treasury.repository;

import com.safostudio.payment.provider.service.TreasuryGateway;
import com.safostudio.payment.shared.security.DataScope;
import java.math.BigDecimal;
import java.sql.Timestamp;
import java.util.List;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

@Repository
@RequiredArgsConstructor
@Transactional(propagation = Propagation.MANDATORY)
public class TreasuryRepository {
  public enum Resource {
    DESTINATIONS,
    PAYOUTS,
    REPORTS,
    CASES,
    RECOVERIES,
    HOLDS,
    IMPORTS
  }

  public record Entry(
      UUID id,
      UUID organizationId,
      String kind,
      String state,
      String amount,
      String currency,
      String reference,
      String version,
      String detail,
      String createdAt) {}

  public record Plan(
      String action,
      UUID payoutId,
      UUID token,
      Long fence,
      UUID accountId,
      String adapter,
      String amount,
      String currency,
      String beneficiaryReference,
      String providerReference) {}

  public record Source(UUID accountId, String adapter) {}

  public record Position(
      String currency,
      String reportCash,
      String sourceAvailable,
      String sourcePending,
      String sourceHeld,
      String bookAssets,
      String merchantLiabilities,
      String merchantReceivables,
      String feeIncome,
      String balanceGap) {}

  public List<Position> positions(UUID report) {
    DataScope.platform();
    return jdbc.query(
        "SELECT * FROM treasury_position(?)",
        (r, n) ->
            new Position(
                r.getString(1),
                r.getString(2),
                r.getString(3),
                r.getString(4),
                r.getString(5),
                r.getString(6),
                r.getString(7),
                r.getString(8),
                r.getString(9),
                r.getString(10)),
        report);
  }

  public UUID refreshCase(UUID id) {
    return uuid("SELECT reconciliation_refresh(?)", id);
  }

  public UUID requestImport(UUID account, long from, long until, UUID reference) {
    return uuid("SELECT settlement_request_import(?,?,?,?)", account, from, until, reference);
  }

  public UUID importComplete(UUID report) {
    return uuid("SELECT treasury_import_complete(?)", report);
  }

  public UUID defer(UUID item) {
    return uuid("SELECT treasury_defer(?)", item);
  }

  public List<Integer> unfundedLines(UUID report) {
    DataScope.platform();
    return jdbc.queryForList(
        "SELECT line_no FROM settlement_lines WHERE report_id=? AND kind='SALE' AND outcome='CONFIRMED_SUCCESS' AND funding_journal_id IS NULL ORDER BY line_no LIMIT 200",
        Integer.class,
        report);
  }

  public record Batch(
      String currency,
      int saleCount,
      String gross,
      String fees,
      String net,
      String refunds,
      String payouts,
      String transfers) {}

  private final JdbcTemplate jdbc;
  private final ObjectMapper json = new ObjectMapper();

  public List<Entry> list(Resource resource, DataScope.Cursor cursor) {
    var scope = DataScope.current();
    if (cursor != null) cursor.require("treasury-" + resource.name());
    String projection =
        switch (resource) {
          case IMPORTS ->
              "SELECT id,NULL::uuid AS organization_id,'IMPORT' AS kind,state,NULL::numeric AS amount,NULL::text AS currency,provider_account_id::text AS reference,'0' AS version,period_from||'..'||period_until AS detail,created_at FROM settlement_import_requests";
          case DESTINATIONS ->
              "SELECT id,organization_id,'DESTINATION' AS kind,state,NULL::numeric AS amount,currency,beneficiary_reference AS reference,version::text,verification_reference AS detail,created_at FROM payout_destinations";
          case PAYOUTS ->
              "SELECT p.id,p.organization_id,'PAYOUT' AS kind,p.state,p.amount,p.currency,p.beneficiary_reference AS reference,p.fence::text AS version,COALESCE(a.payload_hash,'')||' | '||p.request_reference||' | '||COALESCE(p.provider_reference,'') AS detail,p.created_at FROM payout_requests p LEFT JOIN ledger_approvals a ON a.id=p.approval_id";
          case REPORTS ->
              "SELECT id,NULL::uuid AS organization_id,'REPORT' AS kind,state,NULL::numeric AS amount,NULL::text AS currency,provider_account_id::text AS reference,'0' AS version,imported_count||'/'||expected_count||' | '||period_from||'..'||period_until AS detail,created_at FROM settlement_reports";
          case CASES ->
              "SELECT id,organization_id,category AS kind,state,NULL::numeric AS amount,NULL::text AS currency,code AS reference,version::text,severity||' | '||COALESCE(reason,'')||' | '||report_id::text AS detail,created_at FROM reconciliation_cases";
          case RECOVERIES ->
              "SELECT id,organization_id,kind,state,amount,currency,request_reference AS reference,'0' AS version,reason AS detail,created_at FROM treasury_recoveries";
          case HOLDS ->
              "SELECT id,organization_id,'HOLD' AS kind,CASE WHEN released_at IS NULL THEN 'ACTIVE' ELSE 'RELEASED' END AS state,amount,currency,id::text AS reference,'0' AS version,reason AS detail,created_at FROM treasury_holds";
        };
    return jdbc.query(
        "SELECT * FROM ("
            + projection
            + ") entries WHERE (?::timestamptz IS NULL OR (created_at,id)<(?::timestamptz,?::uuid)) ORDER BY created_at DESC,id DESC LIMIT 51",
        (r, n) ->
            new Entry(
                r.getObject("id", UUID.class),
                r.getObject("organization_id", UUID.class),
                r.getString("kind"),
                r.getString("state"),
                r.getString("amount"),
                r.getString("currency"),
                r.getString("reference"),
                r.getString("version"),
                r.getString("detail"),
                r.getTimestamp("created_at").toInstant().toString()),
        cursor == null ? null : Timestamp.from(cursor.createdAt()),
        cursor == null ? null : Timestamp.from(cursor.createdAt()),
        cursor == null ? null : cursor.id());
  }

  public List<Batch> batches(UUID report) {
    DataScope.platform();
    return jdbc.query(
        "SELECT currency,sale_count,gross,fees,net,refunds,payouts,transfers FROM settlement_batches WHERE report_id=? ORDER BY currency",
        (r, n) ->
            new Batch(
                r.getString(1),
                r.getInt(2),
                r.getString(3),
                r.getString(4),
                r.getString(5),
                r.getString(6),
                r.getString(7),
                r.getString(8)),
        report);
  }

  public UUID destination(UUID binding, String reference, String currency) {
    return uuid("SELECT payout_destination_request(?,?,?)", binding, reference, currency);
  }

  public UUID reviewDestination(UUID id, long version, String verification, boolean revoke) {
    return uuid("SELECT payout_destination_review(?,?,?,?)", id, version, verification, revoke);
  }

  public UUID request(
      UUID binding,
      UUID destination,
      BigDecimal amount,
      String currency,
      String reference,
      String reason) {
    return uuid(
        "SELECT payout_request(?,?,?,?,?,?)",
        binding,
        destination,
        amount,
        currency,
        reference,
        reason);
  }

  public UUID prepare(UUID payout) {
    return uuid("SELECT payout_prepare_approval(?)", payout);
  }

  public UUID approve(UUID payout, String hash) {
    var scope = DataScope.platform();
    var approval =
        jdbc.queryForObject(
            "SELECT approval_id FROM payout_requests WHERE id=? AND platform_entity_id=? AND environment=?",
            UUID.class,
            payout,
            scope.id(),
            scope.environment().name());
    return uuid("SELECT ledger_approve(?,?)", approval, hash);
  }

  public UUID reserve(UUID payout) {
    return uuid("SELECT payout_reserve(?)", payout);
  }

  public boolean cancel(UUID payout) {
    return Boolean.TRUE.equals(
        jdbc.queryForObject("SELECT payout_cancel(?)", Boolean.class, payout));
  }

  public Plan dispatch(UUID payout) {
    String value = jdbc.queryForObject("SELECT payout_dispatch(?)::text", String.class, payout);
    return value == null ? null : json.readValue(value, Plan.class);
  }

  public boolean record(Plan plan, String outcome, String reference) {
    return Boolean.TRUE.equals(
        jdbc.queryForObject(
            "SELECT payout_record(?,?,?,?,?)",
            Boolean.class,
            plan.payoutId(),
            plan.token(),
            plan.fence(),
            outcome,
            reference));
  }

  public UUID post(UUID payout) {
    return uuid("SELECT payout_post(?)", payout);
  }

  public UUID releaseCancelled(UUID payout) {
    return uuid("SELECT payout_release_cancelled(?)", payout);
  }

  public Source source(UUID account) {
    DataScope.platform();
    return jdbc.queryForObject(
        "SELECT * FROM treasury_source(?)",
        (r, n) -> new Source(r.getObject(1, UUID.class), r.getString(2)),
        account);
  }

  public void importPage(TreasuryGateway.Report page) {
    uuid(
        "SELECT settlement_begin(?,?,?,?,?)",
        page.reportId(),
        page.accountId(),
        page.from(),
        page.until(),
        page.total());
    jdbc.queryForObject(
        "SELECT settlement_page(?,?,?::jsonb)",
        Integer.class,
        page.reportId(),
        page.offset(),
        json.writeValueAsString(page.lines()));
  }

  public UUID finish(UUID report) {
    return uuid("SELECT settlement_finish(?)", report);
  }

  public UUID approveReport(UUID report) {
    return uuid("SELECT settlement_approve(?)", report);
  }

  public UUID fund(UUID report, int line) {
    return uuid("SELECT settlement_fund(?,?)", report, line);
  }

  public UUID review(UUID id, long version, String reason, boolean repair) {
    return uuid("SELECT reconciliation_review(?,?,?,?)", id, version, reason, repair);
  }

  public UUID repair(UUID id) {
    return uuid("SELECT reconciliation_repair(?)", id);
  }

  public UUID hold(UUID org, UUID binding, BigDecimal amount, String currency, String reason) {
    return uuid("SELECT treasury_hold(?,?,?,?,?)", org, binding, amount, currency, reason);
  }

  public UUID release(UUID id, String reason) {
    return uuid("SELECT treasury_release_hold(?,?)", id, reason);
  }

  public UUID recovery(UUID refund, UUID binding, BigDecimal amount, String key, String reason) {
    return uuid(
        "SELECT treasury_recovery_request(?,?,?,?,?)", refund, binding, amount, key, reason);
  }

  public UUID approveRecovery(UUID id) {
    return uuid("SELECT treasury_recovery_approve(?)", id);
  }

  public UUID postRecovery(UUID id) {
    return uuid("SELECT treasury_recovery_post(?)", id);
  }

  private UUID uuid(String sql, Object... args) {
    return jdbc.queryForObject(sql, UUID.class, args);
  }
}
