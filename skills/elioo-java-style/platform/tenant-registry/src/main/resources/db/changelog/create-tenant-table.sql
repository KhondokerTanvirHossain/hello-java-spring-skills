--liquibase formatted sql

--changeset elioo:2026-12-08-create-tenant-table
--comment: One row per tenant (P51, GUIDE §18): its identity, placements, status and offboarding policy. A removed tenant stays, as proof.
-- Host names are in tenant_host, the lifecycle's steps in tenant_step, what happened in tenant_history.
-- A stated exception to the table rules (GUIDE §10): the key is the tenant's slug, not a UUIDv7, because the
-- slug is the tenant's name everywhere (schema, roles, realm, topics) and never changes.
CREATE TABLE registry.tenant (
    id                      text        PRIMARY KEY CHECK (id ~ '^[a-z][a-z0-9-]{1,30}$'),
    name                    text        NOT NULL CHECK (length(name) BETWEEN 1 AND 200),
    modes                   text[]      NOT NULL CHECK (cardinality(modes) >= 1 AND modes <@ ARRAY['realm', 'organization', 'api-client']),
    realm                   text,
    organization_id         text,
    client_ids              text[]      NOT NULL DEFAULT '{}',
    placements              jsonb       NOT NULL DEFAULT '{}' CHECK (jsonb_typeof(placements) = 'object'),
    status                  text        NOT NULL CHECK (status IN ('provisioning', 'active', 'suspended', 'offboarding', 'removed')),
    status_reason           text,
    plan                    text,
    export_required         boolean     NOT NULL DEFAULT true,
    grace_days              integer     NOT NULL DEFAULT 90 CHECK (grace_days >= 0),
    data_retention_days     integer     NOT NULL DEFAULT 0 CHECK (data_retention_days >= 0),
    audit_retention         text        NOT NULL DEFAULT 'with-data' CHECK (audit_retention ~ '^(with-data|P([0-9]+Y)?([0-9]+M)?([0-9]+D)?)$' AND audit_retention <> 'P'),
    requests_per_second     integer     NOT NULL CHECK (requests_per_second >= 1),
    first_admin             jsonb       CHECK (first_admin IS NULL OR jsonb_typeof(first_admin) = 'object'),
    api_client              jsonb       CHECK (api_client IS NULL OR jsonb_typeof(api_client) = 'object'),
    created_at              timestamptz NOT NULL DEFAULT now(),
    updated_at              timestamptz NOT NULL DEFAULT now(),
    offboarding_started_at  timestamptz,
    handed_over_at          timestamptz,
    handed_over_by          text,
    removed_at              timestamptz,
    version                 bigint      NOT NULL DEFAULT 0
);

CREATE INDEX idx_tenant_status ON registry.tenant (status);

COMMENT ON TABLE registry.tenant IS 'One row per tenant (P51). A removed tenant keeps its row, with no data, as proof of removal. A stated exception to the table rules: the key is the slug.';
COMMENT ON COLUMN registry.tenant.id IS 'The tenant''s slug, immutable: ^[a-z][a-z0-9-]{1,30}$. Every derived name (schema, roles, realm) is built from it.';
COMMENT ON COLUMN registry.tenant.name IS 'The display name.';
COMMENT ON COLUMN registry.tenant.modes IS 'One or more of realm, organization, api-client: how the tenant''s people and machines sign in.';
COMMENT ON COLUMN registry.tenant.realm IS 'The Keycloak realm (t-<slug>) once created; null before, and in modes without realm.';
COMMENT ON COLUMN registry.tenant.organization_id IS 'Keycloak''s id of the tenant''s organization once created; null before, and in modes without organization.';
COMMENT ON COLUMN registry.tenant.client_ids IS 'The tenant''s API client ids (api-<slug>) once created; empty before, and in modes without api-client.';
COMMENT ON COLUMN registry.tenant.placements IS 'Per bounded context: the database alias and the schema (t_<slug>) holding the tenant''s data.';
COMMENT ON COLUMN registry.tenant.status IS 'provisioning, active, suspended, offboarding or removed. The gateway refuses a tenant that is not active.';
COMMENT ON COLUMN registry.tenant.status_reason IS 'Why the tenant is in this status, when it is not the usual way in (a failed migration, an operator''s note).';
COMMENT ON COLUMN registry.tenant.plan IS 'Free text for now.';
COMMENT ON COLUMN registry.tenant.export_required IS 'Whether leaving needs an export handed over first (default yes).';
COMMENT ON COLUMN registry.tenant.grace_days IS 'Days after offboarding starts before removal (default 90).';
COMMENT ON COLUMN registry.tenant.data_retention_days IS 'Days data is kept after offboarding starts, if longer than the grace period (default 0: none).';
COMMENT ON COLUMN registry.tenant.audit_retention IS 'with-data (the audit streams go with the tenant''s data) or an ISO-8601 period such as P2Y, counted from removed_at.';
COMMENT ON COLUMN registry.tenant.requests_per_second IS 'The tenant''s rate limit at the gateway.';
COMMENT ON COLUMN registry.tenant.first_admin IS 'Who the first admin user is (realm and organization modes); never a password.';
COMMENT ON COLUMN registry.tenant.api_client IS 'What the API client is allowed (api-client mode); never its secret.';
COMMENT ON COLUMN registry.tenant.created_at IS 'When the record was created.';
COMMENT ON COLUMN registry.tenant.updated_at IS 'When the record last changed.';
COMMENT ON COLUMN registry.tenant.offboarding_started_at IS 'When offboarding began; removal is due from here plus the larger of the grace period and the retention.';
COMMENT ON COLUMN registry.tenant.handed_over_at IS 'When a platform admin confirmed the export was handed over.';
COMMENT ON COLUMN registry.tenant.handed_over_by IS 'Who confirmed the hand-over.';
COMMENT ON COLUMN registry.tenant.removed_at IS 'When the tenant''s data and identity were removed.';
COMMENT ON COLUMN registry.tenant.version IS 'Optimistic-lock counter: a change made on a stale read updates no row.';

--rollback DROP TABLE registry.tenant;
