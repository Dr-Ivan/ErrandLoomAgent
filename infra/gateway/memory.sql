\getenv app_password ERRANDLOOM_DB_PASSWORD

SELECT 'CREATE ROLE errandloom_app'
WHERE NOT EXISTS (SELECT FROM pg_roles WHERE rolname = 'errandloom_app')
\gexec

ALTER ROLE errandloom_app LOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE NOREPLICATION PASSWORD :'app_password';

SELECT 'CREATE DATABASE errandloom'
WHERE NOT EXISTS (SELECT FROM pg_database WHERE datname = 'errandloom')
\gexec

REVOKE CONNECT, TEMPORARY ON DATABASE errandloom FROM PUBLIC;
GRANT CONNECT ON DATABASE errandloom TO errandloom_app;

\connect errandloom

BEGIN;

CREATE SCHEMA IF NOT EXISTS agent_memory;

CREATE TABLE IF NOT EXISTS agent_memory.sessions (
    id uuid PRIMARY KEY,
    workspace text NOT NULL,
    summary text NOT NULL DEFAULT '',
    summarized_through integer NOT NULL DEFAULT 0,
    last_turn integer NOT NULL DEFAULT 0,
    CHECK (summarized_through BETWEEN 0 AND last_turn)
);

CREATE TABLE IF NOT EXISTS agent_memory.turns (
    session_id uuid NOT NULL REFERENCES agent_memory.sessions(id),
    turn_number integer NOT NULL CHECK (turn_number > 0),
    user_text text NOT NULL,
    answer_text text NOT NULL,
    PRIMARY KEY (session_id, turn_number)
);

CREATE TABLE IF NOT EXISTS agent_memory.entries (
    id uuid PRIMARY KEY,
    workspace text NOT NULL,
    text text NOT NULL,
    embedding_space text NOT NULL,
    dimensions integer NOT NULL CHECK (dimensions > 0),
    embedding real[] NOT NULL CHECK (array_ndims(embedding) = 1 AND cardinality(embedding) = dimensions),
    created_at timestamptz NOT NULL DEFAULT now()
);

CREATE INDEX IF NOT EXISTS entries_workspace_space_idx ON agent_memory.entries (workspace, embedding_space, dimensions);

GRANT USAGE ON SCHEMA agent_memory TO errandloom_app;
GRANT SELECT, INSERT, UPDATE ON agent_memory.sessions TO errandloom_app;
GRANT SELECT, INSERT ON agent_memory.turns TO errandloom_app;
GRANT SELECT, INSERT, DELETE ON agent_memory.entries TO errandloom_app;

COMMIT;
