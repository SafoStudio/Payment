package com.safostudio.payment.organization.repository;

import com.safostudio.payment.organization.domain.Invitation;
import com.safostudio.payment.organization.domain.InvitationStatus;
import com.safostudio.payment.organization.domain.Membership;
import com.safostudio.payment.organization.domain.MembershipStatus;
import com.safostudio.payment.organization.domain.Organization;
import com.safostudio.payment.organization.domain.OrganizationRole;
import com.safostudio.payment.organization.domain.OrganizationStatus;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Repository
@RequiredArgsConstructor
@Transactional(propagation = Propagation.MANDATORY)
public class OrganizationRepository {
  private final JdbcTemplate jdbc;
  private static final RowMapper<Organization> ORGANIZATION =
      (r, n) ->
          new Organization(
              r.getObject("id", UUID.class),
              r.getString("name"),
              OrganizationStatus.valueOf(r.getString("status")),
              r.getLong("version"),
              r.getTimestamp("created_at").toInstant(),
              r.getTimestamp("updated_at").toInstant());
  private static final RowMapper<Membership> MEMBERSHIP =
      (r, n) ->
          new Membership(
              r.getObject("id", UUID.class),
              r.getObject("organization_id", UUID.class),
              r.getObject("user_id", UUID.class),
              OrganizationRole.valueOf(r.getString("role")),
              MembershipStatus.valueOf(r.getString("status")),
              r.getLong("version"),
              r.getTimestamp("created_at").toInstant(),
              r.getTimestamp("updated_at").toInstant());
  private static final RowMapper<Invitation> INVITATION =
      (r, n) ->
          new Invitation(
              r.getObject("id", UUID.class),
              r.getObject("organization_id", UUID.class),
              r.getString("email"),
              OrganizationRole.valueOf(r.getString("role")),
              InvitationStatus.valueOf(r.getString("status")),
              r.getObject("invited_by", UUID.class),
              r.getTimestamp("expires_at").toInstant(),
              r.getTimestamp("created_at").toInstant());

  public void selectContext(UUID organizationId) {
    jdbc.queryForObject(
        "SELECT set_config('app.organization_id', ?, true)",
        String.class,
        organizationId.toString());
  }

  public Organization insert(String name, UUID actor) {
    UUID id = UUID.randomUUID();
    Instant now = Instant.now();
    jdbc.update(
        "INSERT INTO organizations(id,name,created_by,created_at,updated_at) VALUES (?,?,?,?,?)",
        id,
        name,
        actor,
        Timestamp.from(now),
        Timestamp.from(now));
    return new Organization(id, name, OrganizationStatus.ACTIVE, 0, now, now);
  }

  public Optional<Organization> find(UUID id, boolean lock) {
    return jdbc
        .query(
            "SELECT * FROM organizations WHERE id = ?" + (lock ? " FOR UPDATE" : ""),
            ORGANIZATION,
            id)
        .stream()
        .findFirst();
  }

  public List<Organization> findForUser(UUID userId) {
    return jdbc.query(
        "SELECT o.* FROM organizations o JOIN organization_memberships m ON m.organization_id=o.id WHERE m.user_id=? AND m.status <> 'REMOVED' ORDER BY o.created_at,o.id",
        ORGANIZATION,
        userId);
  }

  public Optional<Membership> findMembership(UUID organizationId, UUID userId) {
    return jdbc
        .query(
            "SELECT * FROM organization_memberships WHERE organization_id=? AND user_id=?",
            MEMBERSHIP,
            organizationId,
            userId)
        .stream()
        .findFirst();
  }

  public Optional<Membership> findMember(UUID organizationId, UUID memberId) {
    return jdbc
        .query(
            "SELECT * FROM organization_memberships WHERE organization_id=? AND id=?",
            MEMBERSHIP,
            organizationId,
            memberId)
        .stream()
        .findFirst();
  }

  public List<Membership> members(UUID organizationId) {
    return jdbc.query(
        "SELECT * FROM organization_memberships WHERE organization_id=? ORDER BY created_at,id LIMIT 500",
        MEMBERSHIP,
        organizationId);
  }

  public void addMember(UUID org, UUID user, OrganizationRole role) {
    jdbc.update(
        "INSERT INTO organization_memberships(id,organization_id,user_id,role) VALUES (?,?,?,?)",
        UUID.randomUUID(),
        org,
        user,
        role.name());
  }

  public boolean updateMember(Membership member, OrganizationRole role, MembershipStatus status) {
    return jdbc.update(
            "UPDATE organization_memberships SET role=?,status=?,version=version+1,updated_at=now() WHERE organization_id=? AND id=? AND version=?",
            role.name(),
            status.name(),
            member.organizationId(),
            member.id(),
            member.version())
        == 1;
  }

  public Invitation insertInvitation(
      UUID org,
      String email,
      OrganizationRole role,
      String tokenHash,
      UUID actor,
      Instant expiresAt) {
    jdbc.update(
        "UPDATE organization_invitations SET status=CASE WHEN expires_at<=now() THEN 'EXPIRED' ELSE 'REVOKED' END,updated_at=now() WHERE organization_id=? AND email=? AND status='PENDING'",
        org,
        email);
    UUID id = UUID.randomUUID();
    jdbc.update(
        "INSERT INTO organization_invitations(id,organization_id,email,role,token_hash,invited_by,expires_at) VALUES (?,?,?,?,?,?,?)",
        id,
        org,
        email,
        role.name(),
        tokenHash,
        actor,
        Timestamp.from(expiresAt));
    return new Invitation(
        id, org, email, role, InvitationStatus.PENDING, actor, expiresAt, Instant.now());
  }

  public Optional<Invitation> findInvitationByHash(String tokenHash, boolean lock) {
    return jdbc
        .query(
            "SELECT * FROM organization_invitations WHERE token_hash=?"
                + (lock ? " FOR UPDATE" : ""),
            INVITATION,
            tokenHash)
        .stream()
        .findFirst();
  }

  public List<Invitation> invitations(UUID org) {
    return jdbc.query(
        "SELECT * FROM organization_invitations WHERE organization_id=? ORDER BY created_at DESC,id LIMIT 200",
        INVITATION,
        org);
  }

  public void acceptInvitation(UUID org, UUID id, UUID user) {
    if (jdbc.update(
            "UPDATE organization_invitations SET status='ACCEPTED',accepted_by=?,updated_at=now() WHERE organization_id=? AND id=? AND status='PENDING' AND expires_at>now()",
            user,
            org,
            id)
        != 1) throw new IllegalStateException("Invitation state changed");
  }

  public boolean revokeInvitation(UUID org, UUID id) {
    return jdbc.update(
            "UPDATE organization_invitations SET status='REVOKED',updated_at=now() WHERE organization_id=? AND id=? AND status='PENDING'",
            org,
            id)
        == 1;
  }
}
