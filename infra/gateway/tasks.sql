\connect errandloom

BEGIN;

CREATE SCHEMA IF NOT EXISTS agent_tasks;

CREATE TABLE IF NOT EXISTS agent_tasks.tasks (
    id uuid PRIMARY KEY,
    session_id uuid NOT NULL REFERENCES agent_memory.sessions(id),
    request_text text NOT NULL CHECK (octet_length(request_text) BETWEEN 1 AND 8192),
    status text NOT NULL DEFAULT 'queued' CHECK (status IN ('queued', 'running', 'succeeded', 'failed')),
    outcome text,
    created_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    started_at timestamptz,
    finished_at timestamptz,
    telegram_bot_id bigint,
    telegram_chat_id bigint,
    CHECK ((telegram_bot_id IS NULL) = (telegram_chat_id IS NULL)),
    CHECK ((status = 'queued') = (started_at IS NULL)),
    CHECK ((status IN ('succeeded', 'failed')) = (finished_at IS NOT NULL)),
    CHECK ((finished_at IS NULL) = (outcome IS NULL))
);

CREATE INDEX IF NOT EXISTS tasks_queued_idx ON agent_tasks.tasks (created_at, id) WHERE status = 'queued';
CREATE INDEX IF NOT EXISTS tasks_running_idx ON agent_tasks.tasks (session_id) WHERE status = 'running';
CREATE INDEX IF NOT EXISTS tasks_session_idx ON agent_tasks.tasks (session_id, created_at DESC, id);

CREATE TABLE IF NOT EXISTS agent_tasks.telegram_sessions (
    bot_id bigint NOT NULL,
    chat_id bigint NOT NULL,
    workspace text NOT NULL,
    session_id uuid NOT NULL REFERENCES agent_memory.sessions(id),
    PRIMARY KEY (bot_id, chat_id, workspace)
);

CREATE TABLE IF NOT EXISTS agent_tasks.telegram_updates (
    bot_id bigint NOT NULL,
    update_id bigint NOT NULL,
    PRIMARY KEY (bot_id, update_id)
);

CREATE TABLE IF NOT EXISTS agent_tasks.telegram_outbox (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    bot_id bigint NOT NULL,
    chat_id bigint NOT NULL,
    workspace text NOT NULL,
    body text NOT NULL CHECK (char_length(body) BETWEEN 1 AND 4096),
    next_attempt_at timestamptz NOT NULL DEFAULT clock_timestamp()
);

CREATE INDEX IF NOT EXISTS telegram_outbox_recipient_idx
    ON agent_tasks.telegram_outbox (bot_id, chat_id, workspace, id);

GRANT USAGE ON SCHEMA agent_tasks TO errandloom_app;
GRANT SELECT, INSERT, UPDATE ON agent_tasks.tasks, agent_tasks.telegram_sessions TO errandloom_app;
GRANT SELECT, INSERT ON agent_tasks.telegram_updates TO errandloom_app;
GRANT SELECT, INSERT, UPDATE, DELETE ON agent_tasks.telegram_outbox TO errandloom_app;

COMMIT;
