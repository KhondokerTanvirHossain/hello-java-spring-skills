--liquibase formatted sql

--changeset elioo:2026-12-04-create-flag-registration-table
--comment: Service registrations (§5.3): one row per registered route flag or switch, so the console can show what no service registers any more.
--
--   uid         the feature uid (a route flag) or property name (a switch); one row per flag.
--   released    a route's @Unreleased state at its last registration; NULL for a switch.
--
-- One changeset per file; never edit this file once it has been applied. No IF NOT EXISTS (D12).
CREATE TABLE flags.flag_registration (
    uid                  character varying(100)   NOT NULL,
    kind                 character varying(16)    NOT NULL,
    service              character varying(100)   NOT NULL,
    released             boolean,
    first_registered_at  timestamp with time zone NOT NULL,
    last_registered_at   timestamp with time zone NOT NULL,
    CONSTRAINT flag_registration_pkey PRIMARY KEY (uid),
    CONSTRAINT flag_registration_kind_chk CHECK (kind IN ('ROUTE', 'SWITCH')),
    -- A route always says whether it is released; a switch never does.
    CONSTRAINT flag_registration_released_chk CHECK ((kind = 'ROUTE') = (released IS NOT NULL)),
    CONSTRAINT flag_registration_order_chk CHECK (last_registered_at >= first_registered_at)
);

-- The stale page and the release rule read one service's rows.
CREATE INDEX idx_flag_registration_service ON flags.flag_registration (service);

COMMENT ON TABLE  flags.flag_registration                     IS 'What each service registered, and when it last did.';
COMMENT ON COLUMN flags.flag_registration.uid                 IS 'The feature uid (ROUTE) or property name (SWITCH).';
COMMENT ON COLUMN flags.flag_registration.kind                IS 'ROUTE (a route flag, a feature) or SWITCH (a property).';
COMMENT ON COLUMN flags.flag_registration.service             IS 'The service that registered it (spring.application.name).';
COMMENT ON COLUMN flags.flag_registration.released            IS 'ROUTE: false while the route is @Unreleased; NULL for a SWITCH.';
COMMENT ON COLUMN flags.flag_registration.first_registered_at IS 'When a service first registered it.';
COMMENT ON COLUMN flags.flag_registration.last_registered_at  IS 'When a service last registered it.';

--rollback DROP TABLE flags.flag_registration;
