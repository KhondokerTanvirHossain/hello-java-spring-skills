--liquibase formatted sql

--changeset elioo:2026-12-08-create-tenant-host-table
--comment: The host names a tenant is reached at (P51, GUIDE §18), first the one the gateway shows.
-- A stated exception to the table rules (GUIDE §10): the key is the host itself, which is what makes a host
-- belong to one tenant; no audit columns, because a host is replaced with its tenant's change.
CREATE TABLE registry.tenant_host (
    host      text    PRIMARY KEY CHECK (host = lower(host) AND host !~ '\.$' AND host ~ '^[a-z0-9]([a-z0-9.-]*[a-z0-9])?$'),
    tenant_id text    NOT NULL REFERENCES registry.tenant (id),
    position  integer NOT NULL CHECK (position >= 0),
    UNIQUE (tenant_id, position)
);

COMMENT ON TABLE registry.tenant_host IS 'The hosts of each tenant (P51). The key is the host, so two tenants never claim one. A stated exception to the table rules.';
COMMENT ON COLUMN registry.tenant_host.host IS 'The host name in lower case with no trailing dot; a second tenant''s claim of it is refused.';
COMMENT ON COLUMN registry.tenant_host.tenant_id IS 'The tenant the host belongs to.';
COMMENT ON COLUMN registry.tenant_host.position IS 'The host''s place in its tenant''s list; 0 is the first, which the gateway shows.';

--rollback DROP TABLE registry.tenant_host;
