package com.safostudio.payment.shared.security;

/** Permission codes shared by role definitions, authorization checks and API scopes. */
public final class Permissions {
  private Permissions() {}

  public static final class Platform {
    private Platform() {}

    public static final String CASE_READ = "platform:case:read";
    public static final String CATALOG_MANAGE = "platform:catalog:manage";
    public static final String LEDGER_APPROVE = "platform:ledger:approve";
    public static final String LEDGER_POST = "platform:ledger:post";
    public static final String LEDGER_REPAIR = "platform:ledger:repair";
    public static final String LEDGER_REPAIR_REQUEST = "platform:ledger:repair:request";
    public static final String PAYMENT_EXECUTE = "platform:payment:execute";
    public static final String PROVIDER_ACCOUNT_MANAGE = "platform:provider_account:manage";
    public static final String PROVIDER_ACCOUNT_READ = "platform:provider_account:read";
    public static final String PROVIDER_EVENT_INGEST = "platform:provider_event:ingest";
    public static final String PROVIDER_EVENT_PROCESS = "platform:provider_event:process";
    public static final String PROVIDER_SECRET_EXECUTE = "platform:provider_secret:execute";
    public static final String PROVIDER_SECRET_MANAGE = "platform:provider_secret:manage";
    public static final String RECONCILIATION_READ = "platform:reconciliation:read";
    public static final String REFUND_EXECUTE = "platform:refund:execute";
    public static final String RISK_READ = "platform:risk:read";
    public static final String TREASURY_READ = "platform:treasury:read";
    public static final String USER_MANAGE = "platform:user:manage";
    public static final String USER_READ = "platform:user:read";
    public static final String VERIFICATION_REVIEW = "platform:verification:review";
  }

  public static final class Organization {
    private Organization() {}

    public static final String API_KEY_READ = "org:api_key:read";
    public static final String API_KEY_WRITE = "org:api_key:write";
    public static final String AUDIT_READ = "org:audit:read";
    public static final String AUTOMATION_CONFIGURE = "org:automation:configure";
    public static final String AUTOMATION_READ = "org:automation:read";
    public static final String AUTOMATION_RUN = "org:automation:run";
    public static final String EXPORT_CREATE = "org:export:create";
    public static final String FEE_READ = "org:fee:read";
    public static final String LEDGER_READ = "org:ledger:read";
    public static final String MEMBER_INVITE = "org:member:invite";
    public static final String MEMBER_MANAGE = "org:member:manage";
    public static final String MEMBER_READ = "org:member:read";
    public static final String NOTIFICATION_READ = "org:notification:read";
    public static final String ORGANIZATION_CLOSE = "org:organization:close";
    public static final String ORGANIZATION_READ = "org:organization:read";
    public static final String ORGANIZATION_UPDATE = "org:organization:update";
    public static final String OWNERSHIP_TRANSFER = "org:ownership:transfer";
    public static final String PAYMENT_CANCEL = "org:payment:cancel";
    public static final String PAYMENT_CREATE = "org:payment:create";
    public static final String PAYMENT_READ = "org:payment:read";
    public static final String PAYOUT_APPROVE = "org:payout:approve";
    public static final String PAYOUT_CANCEL = "org:payout:cancel";
    public static final String PAYOUT_READ = "org:payout:read";
    public static final String PAYOUT_REQUEST = "org:payout:request";
    public static final String PAYOUT_DESTINATION_READ = "org:payout_destination:read";
    public static final String PAYOUT_DESTINATION_REQUEST_CHANGE =
        "org:payout_destination:request_change";
    public static final String PROVIDER_CONNECTION_READ = "org:provider_connection:read";
    public static final String PROVIDER_CONNECTION_REQUEST = "org:provider_connection:request";
    public static final String RECONCILIATION_READ = "org:reconciliation:read";
    public static final String REFUND_APPROVE = "org:refund:approve";
    public static final String REFUND_READ = "org:refund:read";
    public static final String REFUND_REQUEST = "org:refund:request";
    public static final String ROUTING_READ = "org:routing:read";
    public static final String ROUTING_WRITE = "org:routing:write";
    public static final String SUPPORT_ACCESS_GRANT = "org:support_access:grant";
    public static final String SUPPORT_ACCESS_READ = "org:support_access:read";
    public static final String WEBHOOK_READ = "org:webhook:read";
    public static final String WEBHOOK_WRITE = "org:webhook:write";
  }
}
