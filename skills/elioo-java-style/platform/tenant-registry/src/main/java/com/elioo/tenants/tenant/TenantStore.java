package com.elioo.tenants.tenant;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.UnaryOperator;

import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;

import com.elioo.tenants.core.util.exception.AppException;
import com.elioo.tenants.core.validation.ErrorCode;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * The tenants in the registry's schema. Every write is one transaction (or the caller's), bumps the version and
 * the update time, and keeps one host with one tenant: hosts are normalized (lower case, one trailing dot removed)
 * before they are compared or stored, and a host that belongs to another tenant is a 409 naming it, with nothing
 * written, never an error from the unique index.
 */
public class TenantStore {

    private static final String COLUMNS = "id, name, array_to_string(modes, ',') AS modes, realm, organization_id,"
            + " array_to_string(client_ids, ',') AS client_ids, placements::text AS placements, status, status_reason,"
            + " plan, export_required, grace_days, data_retention_days, audit_retention, requests_per_second,"
            + " first_admin::text AS first_admin, api_client::text AS api_client, created_at, updated_at,"
            + " offboarding_started_at, handed_over_at, removed_at, version,"
            // The hosts in the same statement: a second query from the row mapper would take a second pooled connection
            // while the first is held (outside a transaction), and run once per tenant. A host is an RFC 1123 name, so
            // it never holds a comma.
            + " (SELECT array_to_string(array_agg(h.host ORDER BY h.position), ',') FROM registry.tenant_host h"
            + " WHERE h.tenant_id = tenant.id) AS hosts";

    private final JdbcClient jdbc;
    private final TransactionTemplate tx;
    private final JsonMapper mapper;
    private final Clock clock;

    public TenantStore(JdbcClient jdbc, TransactionTemplate tx, JsonMapper mapper, Clock clock) {
        this.jdbc = jdbc;
        this.tx = tx;
        this.mapper = mapper;
        this.clock = clock;
    }

    /**
     * Stores a new tenant and its hosts, at version 0.
     *
     * @throws AppException {@code CONFLICT}: the id exists ({@code id: ...}) or a host belongs to another tenant
     *                      ({@code hosts: <host> belongs to another tenant})
     */
    public void insert(Tenant tenant) {
        List<String> hosts = normalized(tenant.hosts());
        tx.executeWithoutResult(status -> {
            if (jdbc.sql("SELECT count(*) FROM registry.tenant WHERE id = :id").param("id", tenant.id())
                    .query(Integer.class).single() > 0) {
                throw new AppException(ErrorCode.CONFLICT, "id: " + tenant.id() + " is taken");
            }
            requireHostsFree(tenant.id(), hosts);
            try {
                jdbc.sql("INSERT INTO registry.tenant (id, name, modes, realm, organization_id, client_ids, placements, status,"
                                + " status_reason, plan, export_required, grace_days, data_retention_days, audit_retention,"
                                + " requests_per_second, first_admin, api_client, created_at, updated_at,"
                                + " offboarding_started_at, handed_over_at, removed_at, version)"
                                + " VALUES (:id, :name, string_to_array(:modes, ','), :realm, :organizationId,"
                                + " COALESCE(string_to_array(NULLIF(:clientIds, ''), ','), '{}'::text[]),"
                                + " CAST(:placements AS jsonb), :status, :statusReason, :plan, :exportRequired, :graceDays,"
                                + " :dataRetentionDays, :auditRetention, :rate, CAST(:firstAdmin AS jsonb),"
                                + " CAST(:apiClient AS jsonb), :createdAt, :updatedAt, :offboardingStartedAt, :handedOverAt,"
                                + " :removedAt, 0)")
                        .params(columns(tenant, tenant.createdAt(), tenant.updatedAt()))
                        .update();
            } catch (DuplicateKeyException e) {
                throw new AppException(ErrorCode.CONFLICT, "id: " + tenant.id() + " is taken", e);
            }
            insertHosts(tenant.id(), hosts);
        });
    }

    /** The tenant, if there is one. */
    public Optional<Tenant> find(String id) {
        return jdbc.sql("SELECT " + COLUMNS + " FROM registry.tenant WHERE id = :id").param("id", id)
                .query(this::row).optional();
    }

    /** The tenant, if there is one, with its row locked until the transaction ends (call inside one). */
    public Optional<Tenant> findLocked(String id) {
        return jdbc.sql("SELECT " + COLUMNS + " FROM registry.tenant WHERE id = :id FOR UPDATE").param("id", id)
                .query(this::row).optional();
    }

    /**
     * The tenant.
     *
     * @throws AppException {@code NOT_FOUND}
     */
    public Tenant get(String id) {
        return find(id).orElseThrow(() -> new AppException(ErrorCode.NOT_FOUND, "tenant: " + id + " does not exist"));
    }

    /** The tenants of one status, or every tenant when it is null, by id. */
    public List<Tenant> list(TenantStatus statusOrNull) {
        String where = statusOrNull == null ? "" : " WHERE status = :status";
        JdbcClient.StatementSpec spec = jdbc.sql("SELECT " + COLUMNS + " FROM registry.tenant" + where + " ORDER BY id");
        if (statusOrNull != null) {
            spec = spec.param("status", statusOrNull.json());
        }
        return spec.query(this::row).list();
    }

    /**
     * Every tenant a republish writes, by id: the live ones, a provisioning one only once its database step is done,
     * and the removed ones, whose record stays on the topic as proof and is sent again with the rest.
     *
     * <p>Each is read under a share lock held to the end of the caller's transaction: a change that is written but not
     * yet committed is waited for, so an event written from this list is never older than one already on the outbox
     * (the Republisher rule).
     */
    public List<Tenant> listPublished() {
        return tx.execute(status -> jdbc.sql("SELECT " + COLUMNS + " FROM registry.tenant"
                + " WHERE (status <> 'provisioning' OR EXISTS (SELECT 1 FROM registry.tenant_step s WHERE s.tenant_id = tenant.id"
                + " AND s.process = 'provision' AND s.step = 'database' AND s.state = 'done'))"
                + " ORDER BY id FOR SHARE OF tenant").query(this::row).list());
    }

    /**
     * Reads the tenant under a row lock, applies the change and writes the result: the version goes up by one and
     * the update time moves forward. The change cannot rename the tenant. A change of hosts replaces them.
     *
     * @return the tenant as written
     * @throws AppException {@code NOT_FOUND}, or {@code CONFLICT} when the change takes a host of another tenant
     */
    public Tenant update(String id, UnaryOperator<Tenant> change) {
        return tx.execute(status -> {
            if (jdbc.sql("SELECT id FROM registry.tenant WHERE id = :id FOR UPDATE").param("id", id).query(String.class)
                    .optional().isEmpty()) {
                throw new AppException(ErrorCode.NOT_FOUND, "tenant: " + id + " does not exist");
            }
            Tenant before = get(id);
            Tenant changed = change.apply(before);
            List<String> hosts = normalized(changed.hosts());
            Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
            // Strictly after the last write: the newest record wins at a consumer.
            Instant updatedAt = now.isAfter(before.updatedAt()) ? now : before.updatedAt().plus(1, ChronoUnit.MICROS);
            Tenant next = new Tenant(id, changed.name(), changed.modes(), changed.identity(), hosts, changed.placements(),
                    changed.status(), changed.statusReason(), changed.plan(), changed.offboarding(), changed.limits(),
                    changed.firstAdmin(), changed.apiClient(), before.createdAt(), updatedAt,
                    changed.offboardingStartedAt(), changed.handedOverAt(), changed.removedAt(), before.version() + 1);
            if (!hosts.equals(before.hosts())) {
                requireHostsFree(id, hosts);
                jdbc.sql("DELETE FROM registry.tenant_host WHERE tenant_id = :id").param("id", id).update();
                insertHosts(id, hosts);
            }
            int written = jdbc.sql("UPDATE registry.tenant SET name = :name, modes = string_to_array(:modes, ','), realm = :realm,"
                            + " organization_id = :organizationId,"
                            + " client_ids = COALESCE(string_to_array(NULLIF(:clientIds, ''), ','), '{}'::text[]),"
                            + " placements = CAST(:placements AS jsonb), status = :status, status_reason = :statusReason,"
                            + " plan = :plan, export_required = :exportRequired, grace_days = :graceDays,"
                            + " data_retention_days = :dataRetentionDays, audit_retention = :auditRetention,"
                            + " requests_per_second = :rate, first_admin = CAST(:firstAdmin AS jsonb),"
                            + " api_client = CAST(:apiClient AS jsonb), updated_at = :updatedAt,"
                            + " offboarding_started_at = :offboardingStartedAt, handed_over_at = :handedOverAt,"
                            + " removed_at = :removedAt, version = :version WHERE id = :id AND version = :expectedVersion")
                    .params(columns(next, next.createdAt(), next.updatedAt()))
                    .param("version", next.version())
                    .param("expectedVersion", before.version())
                    .update();
            // The row is locked and read in this transaction, so exactly one row matches; anything else is a bug.
            if (written != 1) {
                throw new IllegalStateException("tenant " + id + ": the version-guarded update changed " + written + " rows");
            }
            return next;
        });
    }

    /** Records who confirmed the hand-over (call in the transaction that set the time). */
    public void setHandedOverBy(String id, String actor) {
        jdbc.sql("UPDATE registry.tenant SET handed_over_by = :actor WHERE id = :id").param("actor", actor).param("id", id).update();
    }

    private static List<String> normalized(List<String> hosts) {
        return hosts.stream().map(Hosts::normalize).toList();
    }

    /** Refuses, naming the first host that is another tenant's. */
    private void requireHostsFree(String tenantId, List<String> hosts) {
        if (hosts.isEmpty()) {
            return;
        }
        List<String> taken = jdbc.sql("SELECT host FROM registry.tenant_host WHERE host IN (:hosts) AND tenant_id <> :id")
                .param("hosts", hosts).param("id", tenantId).query(String.class).list();
        for (String host : hosts) {
            if (taken.contains(host)) {
                throw new AppException(ErrorCode.CONFLICT, "hosts: " + host + " belongs to another tenant");
            }
        }
    }

    private void insertHosts(String tenantId, List<String> hosts) {
        for (int position = 0; position < hosts.size(); position++) {
            try {
                jdbc.sql("INSERT INTO registry.tenant_host (host, tenant_id, position) VALUES (:host, :id, :position)")
                        .param("host", hosts.get(position)).param("id", tenantId).param("position", position).update();
            } catch (DuplicateKeyException e) {
                // A claim that raced past the check above: the same answer.
                throw new AppException(ErrorCode.CONFLICT, "hosts: " + hosts.get(position) + " belongs to another tenant", e);
            }
        }
    }

    /** The named parameters of an insert or an update of this tenant. */
    private Map<String, Object> columns(Tenant tenant, Instant createdAt, Instant updatedAt) {
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("id", tenant.id());
        p.put("name", tenant.name());
        p.put("modes", String.join(",", tenant.modes().stream().map(TenantMode::json).toList()));
        p.put("realm", tenant.identity().realm());
        p.put("organizationId", tenant.identity().organizationId());
        p.put("clientIds", String.join(",", tenant.identity().clientIds()));
        p.put("placements", placementsJson(tenant.placements()));
        p.put("status", tenant.status().json());
        p.put("statusReason", tenant.statusReason());
        p.put("plan", tenant.plan());
        p.put("exportRequired", tenant.offboarding().exportRequired());
        p.put("graceDays", tenant.offboarding().graceDays());
        p.put("dataRetentionDays", tenant.offboarding().dataRetentionDays());
        p.put("auditRetention", tenant.offboarding().auditRetention().json());
        p.put("rate", tenant.limits().requestsPerSecond());
        p.put("firstAdmin", tenant.firstAdmin() == null ? null : mapper.writeValueAsString(
                mapper.createObjectNode().put("username", tenant.firstAdmin().username()).put("email", tenant.firstAdmin().email())));
        p.put("apiClient", tenant.apiClient() == null ? null : apiClientJson(tenant.apiClient()));
        p.put("createdAt", timestamp(createdAt));
        p.put("updatedAt", timestamp(updatedAt));
        p.put("offboardingStartedAt", timestamp(tenant.offboardingStartedAt()));
        p.put("handedOverAt", timestamp(tenant.handedOverAt()));
        p.put("removedAt", timestamp(tenant.removedAt()));
        return p;
    }

    private static Timestamp timestamp(Instant instant) {
        return instant == null ? null : Timestamp.from(instant);
    }

    private String placementsJson(Map<String, Placement> placements) {
        ObjectNode node = mapper.createObjectNode();
        placements.forEach((context, placement) ->
                node.putObject(context).put("database", placement.database()).put("schema", placement.schema()));
        return mapper.writeValueAsString(node);
    }

    private String apiClientJson(Tenant.ApiClient client) {
        ObjectNode node = mapper.createObjectNode().put("auth", client.auth());
        if (client.jwksUrl() != null) {
            node.put("jwksUrl", client.jwksUrl());
        }
        return mapper.writeValueAsString(node);
    }

    private Tenant row(ResultSet rs, int rowNum) throws SQLException {
        String id = rs.getString("id");
        Set<TenantMode> modes = EnumSet.noneOf(TenantMode.class);
        Arrays.stream(rs.getString("modes").split(",")).forEach(mode -> modes.add(TenantMode.of(mode)));
        String clientIds = rs.getString("client_ids");
        Identity identity = new Identity(rs.getString("realm"), rs.getString("organization_id"),
                clientIds == null || clientIds.isEmpty() ? List.of() : List.of(clientIds.split(",")));
        Map<String, Placement> placements = new LinkedHashMap<>();
        JsonNode placed = mapper.readTree(rs.getString("placements"));
        for (String context : placed.propertyNames()) {
            placements.put(context, new Placement(placed.get(context).get("database").asString(),
                    placed.get(context).get("schema").asString()));
        }
        Tenant.FirstAdmin admin = null;
        if (rs.getString("first_admin") != null) {
            JsonNode node = mapper.readTree(rs.getString("first_admin"));
            admin = new Tenant.FirstAdmin(node.get("username").asString(), node.get("email").asString());
        }
        Tenant.ApiClient client = null;
        if (rs.getString("api_client") != null) {
            JsonNode node = mapper.readTree(rs.getString("api_client"));
            client = new Tenant.ApiClient(node.get("auth").asString(),
                    node.has("jwksUrl") ? node.get("jwksUrl").asString() : null);
        }
        OffboardingPolicy offboarding = new OffboardingPolicy(rs.getBoolean("export_required"), rs.getInt("grace_days"),
                rs.getInt("data_retention_days"), AuditRetention.parse(rs.getString("audit_retention")));
        String hosts = rs.getString("hosts");
        return new Tenant(id, rs.getString("name"), modes, identity,
                hosts == null || hosts.isEmpty() ? new ArrayList<>() : new ArrayList<>(List.of(hosts.split(","))), placements,
                TenantStatus.of(rs.getString("status")), rs.getString("status_reason"), rs.getString("plan"), offboarding,
                new Limits(rs.getInt("requests_per_second")), admin, client, instant(rs, "created_at"),
                instant(rs, "updated_at"), instant(rs, "offboarding_started_at"), instant(rs, "handed_over_at"),
                instant(rs, "removed_at"), rs.getLong("version"));
    }

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        Timestamp value = rs.getTimestamp(column);
        return value == null ? null : value.toInstant();
    }
}
