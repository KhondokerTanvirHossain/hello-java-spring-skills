-- The service's schema. Every table names it ({{schema}}.<table>), so it must exist before the
-- first table. Applied once; never edited.
CREATE SCHEMA IF NOT EXISTS {{schema}};

COMMENT ON SCHEMA {{schema}} IS 'FILL: what this service stores.';
