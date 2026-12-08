-- QFARM MCP server metadata schema, for the embedded SQLite file.
--
-- There are deliberately NO foreign keys between artifact tables: every result stores its own copy
-- of what it needs (a search persists its log.jsonl), so the retention reaper can delete any
-- artifact independently without cascading into another one.
--
-- Types: UUIDs are lower-case TEXT; JSON documents are TEXT; times are INTEGER Unix epoch
-- milliseconds (UTC), so `expires_at < ?` compares numbers. Read them with
-- `datetime(expires_at / 1000, 'unixepoch')` in the sqlite3 shell.
--
-- MetadataDb splits this file on ';' after dropping '--' comments, so keep both out of literals.

CREATE TABLE IF NOT EXISTS uploads (
    upload_uuid           TEXT PRIMARY KEY,
    filename              TEXT,
    rows_total            INTEGER,
    columns_total         INTEGER,
    complete_numeric_rows INTEGER,
    loadable              INTEGER,       -- 0 / 1
    jar_error             TEXT,
    profile_path          TEXT,
    data_path             TEXT,
    created_at            INTEGER NOT NULL,
    expires_at            INTEGER NOT NULL
);

CREATE TABLE IF NOT EXISTS search_runs (
    search_uuid   TEXT PRIMARY KEY,
    upload_uuid   TEXT,                 -- soft lineage, NO FK (artifacts expire independently)
    status        TEXT,
    params        TEXT,                 -- JSON
    tree_stats    TEXT,                 -- JSON
    runtime_stats TEXT,                 -- JSON
    result        TEXT,                 -- JSON: the full tool result, so get_result needs no re-parsing
    run_dir       TEXT,
    archive_path  TEXT,
    sha256        TEXT,
    error         TEXT,
    created_at    INTEGER NOT NULL,
    expires_at    INTEGER NOT NULL
);

CREATE TABLE IF NOT EXISTS validation_runs (
    validation_uuid TEXT PRIMARY KEY,
    search_uuid     TEXT,               -- soft lineage, no FK
    upload_uuid     TEXT,               -- soft lineage, no FK
    status          TEXT,
    params          TEXT,               -- JSON
    stats           TEXT,               -- JSON
    result          TEXT,               -- JSON
    run_dir         TEXT,
    archive_path    TEXT,
    sha256          TEXT,
    error           TEXT,
    created_at      INTEGER NOT NULL,
    expires_at      INTEGER NOT NULL
);

CREATE TABLE IF NOT EXISTS jobs (
    task_id     TEXT PRIMARY KEY,
    kind        TEXT,                   -- 'search' | 'validate'
    status      TEXT,                   -- working | completed | failed | cancelled
    progress    TEXT,                   -- JSON
    request     TEXT,                   -- JSON: the original tool arguments, for durable restart/inspection
    result_uuid TEXT,
    error       TEXT,                   -- JSON
    ttl_ms      INTEGER,
    created_at  INTEGER NOT NULL,
    updated_at  INTEGER NOT NULL
);

CREATE INDEX IF NOT EXISTS uploads_expires_at_idx ON uploads (expires_at);
CREATE INDEX IF NOT EXISTS search_runs_expires_at_idx ON search_runs (expires_at);
CREATE INDEX IF NOT EXISTS validation_runs_expires_at_idx ON validation_runs (expires_at);
CREATE INDEX IF NOT EXISTS jobs_created_at_idx ON jobs (created_at);
CREATE INDEX IF NOT EXISTS jobs_status_idx ON jobs (status);
