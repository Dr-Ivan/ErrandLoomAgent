\connect errandloom

BEGIN;

CREATE SCHEMA IF NOT EXISTS agent_reminders;

CREATE TABLE IF NOT EXISTS agent_reminders.reminders (
    id uuid PRIMARY KEY,
    workspace text NOT NULL,
    message text NOT NULL CHECK (octet_length(message) BETWEEN 1 AND 512),
    due_at timestamptz NOT NULL,
    repeat text NOT NULL CHECK (repeat IN ('once', 'daily', 'weekly')),
    local_time time NOT NULL,
    zone_id text NOT NULL
);

CREATE INDEX IF NOT EXISTS reminders_workspace_due_idx ON agent_reminders.reminders (workspace, due_at, id);

GRANT USAGE ON SCHEMA agent_reminders TO errandloom_app;
GRANT SELECT, INSERT, UPDATE, DELETE ON agent_reminders.reminders TO errandloom_app;

COMMIT;
