--liquibase formatted sql

--changeset elioo:2026-12-06-create-stream-head-table
--comment: Where each stream's chain ends, so one writer per stream is enforced and not assumed.
-- A stated exception to the table rules (GUIDE §10): no audit columns, no soft delete, no UUIDv7 id; one
-- row per stream, moved forward by an UPDATE in the same transaction as each insert into audit_event.
CREATE TABLE audit.stream_head (
    stream    text     PRIMARY KEY,
    last_seq  bigint   NOT NULL,
    last_hash char(64) NOT NULL
);

COMMENT ON TABLE audit.stream_head IS 'The head of each stream''s hash chain (GUIDE §17). A stated exception to the table rules: one row per stream, updated with where last_hash = the expected one, so a consumer that lost its partition cannot fork the chain.';
COMMENT ON COLUMN audit.stream_head.stream IS 'The stream: <topic>:<partition>, or console. A stated exception to the table rules.';
COMMENT ON COLUMN audit.stream_head.last_seq IS 'The seq of the stream''s newest audit_event row. A stated exception to the table rules.';
COMMENT ON COLUMN audit.stream_head.last_hash IS 'That row''s hash; the next row''s prev_hash. A stated exception to the table rules.';

--rollback DROP TABLE audit.stream_head;

--changeset elioo:2026-12-06-create-chain-anchor-table
--comment: The last hash of each stream in a partition before it is dropped, so verification starts from it afterwards.
-- A stated exception to the table rules (GUIDE §10): no audit columns, no soft delete, no UUIDv7 id; written
-- once by the retention run mode, never changed.
CREATE TABLE audit.chain_anchor (
    stream      text        NOT NULL,
    seq         bigint      NOT NULL,
    hash        char(64)    NOT NULL,
    anchored_at timestamptz NOT NULL,
    PRIMARY KEY (stream, seq)
);

COMMENT ON TABLE audit.chain_anchor IS 'Chain anchors (GUIDE §17): the last row of a stream in a dropped partition, kept so the chain stays checkable. A stated exception to the table rules: written once.';
COMMENT ON COLUMN audit.chain_anchor.stream IS 'The stream the anchor belongs to. A stated exception to the table rules.';
COMMENT ON COLUMN audit.chain_anchor.seq IS 'The seq of the anchored row. A stated exception to the table rules.';
COMMENT ON COLUMN audit.chain_anchor.hash IS 'The anchored row''s hash; verification of the next row starts from it. A stated exception to the table rules.';
COMMENT ON COLUMN audit.chain_anchor.anchored_at IS 'When the anchor was written. A stated exception to the table rules.';

--rollback DROP TABLE audit.chain_anchor;
