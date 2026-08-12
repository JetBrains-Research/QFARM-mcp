-- QFARM MCP server metadata schema (§6 of the build specification).
--
-- There are deliberately NO foreign keys between artifact tables: every result stores its own copy
-- of what it needs (a search persists its log.jsonl), so the retention reaper can delete any
-- artifact independently without cascading into another one.

CREATE TABLE IF NOT EXISTS uploads (
    upload_uuid           uuid PRIMARY KEY,
    filename              text,
    rows_total            int,
    columns_total         int,
    complete_numeric_rows int,
    loadable              bool,
    jar_error             text,
    profile_path          text,
    data_path             text,
    created_at            timestamptz NOT NULL,
    expires_at            timestamptz NOT NULL
);

CREATE TABLE IF NOT EXISTS search_runs (
    search_uuid   uuid PRIMARY KEY,
    upload_uuid   uuid,                 -- soft lineage; NO FK (artifacts expire independently)
    status        text,
    params        jsonb,
    tree_stats    jsonb,
    runtime_stats jsonb,
    result        jsonb,                -- the full tool result, so get_result needs no re-parsing
    run_dir       text,
    archive_path  text,
    sha256        text,
    error         text,
    created_at    timestamptz NOT NULL,
    expires_at    timestamptz NOT NULL
);

CREATE TABLE IF NOT EXISTS validation_runs (
    validation_uuid uuid PRIMARY KEY,
    search_uuid     uuid,               -- soft lineage; no FK
    upload_uuid     uuid,               -- soft lineage; no FK
    status          text,
    params          jsonb,
    stats           jsonb,
    result          jsonb,
    run_dir         text,
    archive_path    text,
    sha256          text,
    error           text,
    created_at      timestamptz NOT NULL,
    expires_at      timestamptz NOT NULL
);

CREATE TABLE IF NOT EXISTS jobs (
    task_id     uuid PRIMARY KEY,
    kind        text,                   -- 'search' | 'validate'
    status      text,                   -- working | completed | failed | cancelled
    progress    jsonb,
    request     jsonb,                  -- the original tool arguments, for durable restart/inspection
    result_uuid uuid,
    error       jsonb,
    ttl_ms      bigint,
    created_at  timestamptz NOT NULL,
    updated_at  timestamptz NOT NULL
);

CREATE INDEX IF NOT EXISTS uploads_expires_at_idx ON uploads (expires_at);
CREATE INDEX IF NOT EXISTS search_runs_expires_at_idx ON search_runs (expires_at);
CREATE INDEX IF NOT EXISTS validation_runs_expires_at_idx ON validation_runs (expires_at);
CREATE INDEX IF NOT EXISTS jobs_created_at_idx ON jobs (created_at);
CREATE INDEX IF NOT EXISTS jobs_status_idx ON jobs (status);
