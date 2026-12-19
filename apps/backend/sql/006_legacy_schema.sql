-- Existing installations skip v1. Restore objects that the v2-v5 upgrades
-- assumed were already present, without replaying the historical baseline.
ALTER TABLE users ADD COLUMN IF NOT EXISTS avatar_url TEXT;

CREATE TABLE IF NOT EXISTS auth_identities (
    provider TEXT NOT NULL,
    provider_subject TEXT NOT NULL,
    user_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    email TEXT NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (provider, provider_subject)
);

CREATE INDEX IF NOT EXISTS pairing_sessions_workspace_created_idx
    ON pairing_sessions (workspace_id, created_at DESC);

CREATE INDEX IF NOT EXISTS alarms_device_status_fire_at_idx
    ON alarms (device_id, status, fire_at);

CREATE INDEX IF NOT EXISTS alarms_expires_at_idx
    ON alarms (expires_at);

CREATE TABLE IF NOT EXISTS alarm_events (
    id BIGSERIAL PRIMARY KEY,
    alarm_id TEXT NOT NULL REFERENCES alarms(id) ON DELETE CASCADE,
    device_id TEXT NOT NULL,
    action TEXT NOT NULL,
    minutes INTEGER,
    occurred_at TIMESTAMPTZ NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE INDEX IF NOT EXISTS alarm_events_alarm_id_idx
    ON alarm_events (alarm_id, created_at DESC);

CREATE TABLE IF NOT EXISTS page_views (
    id TEXT PRIMARY KEY,
    count BIGINT NOT NULL DEFAULT 0
);

INSERT INTO page_views (id, count)
VALUES ('homepage', 0)
ON CONFLICT (id) DO NOTHING;

CREATE INDEX IF NOT EXISTS chat_messages_user_id_created_at_idx
    ON chat_messages (user_id, created_at ASC);

CREATE TABLE IF NOT EXISTS user_reports (
    id TEXT PRIMARY KEY,
    user_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    device_id TEXT,
    title TEXT NOT NULL,
    window_start TIMESTAMPTZ NOT NULL,
    window_end TIMESTAMPTZ NOT NULL,
    report_markdown TEXT NOT NULL,
    events JSONB NOT NULL DEFAULT '[]'::JSONB,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE INDEX IF NOT EXISTS user_reports_user_created_idx
    ON user_reports (user_id, created_at DESC);

CREATE TABLE IF NOT EXISTS memory_snapshots (
    id TEXT PRIMARY KEY,
    user_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    device_id TEXT,
    title TEXT NOT NULL,
    reason TEXT NOT NULL,
    memory_payload JSONB NOT NULL,
    runtime_state JSONB,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE INDEX IF NOT EXISTS memory_snapshots_user_created_idx
    ON memory_snapshots (user_id, created_at DESC);

-- Earlier migrations checked the constraint name across all schemas.
DO $$
BEGIN
    IF NOT EXISTS (
        SELECT 1 FROM pg_constraint
        WHERE conrelid = 'memory_chunks'::regclass
          AND conname = 'memory_chunks_user_key_generation_chunk_hash_key'
    ) THEN
        ALTER TABLE memory_chunks
            ADD CONSTRAINT memory_chunks_user_key_generation_chunk_hash_key
            UNIQUE (user_id, memory_key, index_generation, chunk_index, content_hash);
    END IF;
END $$;
