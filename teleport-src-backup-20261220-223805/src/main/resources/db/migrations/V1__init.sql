-- YINIXNetwork Initial Schema (ANSI SQLite + MariaDB compatible)

CREATE TABLE IF NOT EXISTS linked_accounts (
    mc_uuid VARCHAR(36) PRIMARY KEY,
    discord_id VARCHAR(32) NOT NULL UNIQUE,
    discord_tag VARCHAR(64) NOT NULL,
    account_type VARCHAR(16) NOT NULL,
    linked_at BIGINT NOT NULL
);

CREATE TABLE IF NOT EXISTS link_attempts (
    actor_key VARCHAR(64) PRIMARY KEY,
    fail_count INT NOT NULL,
    window_start BIGINT NOT NULL,
    locked_until BIGINT NOT NULL
);

CREATE TABLE IF NOT EXISTS warnings (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    mc_uuid VARCHAR(36) NOT NULL,
    category VARCHAR(24) NOT NULL,
    reason TEXT NOT NULL,
    evidence TEXT,
    issued_by VARCHAR(64) NOT NULL,
    created_at BIGINT NOT NULL,
    expires_at BIGINT NOT NULL,
    revoked_by VARCHAR(64),
    revoked_at BIGINT
);
CREATE INDEX IF NOT EXISTS idx_warnings_uuid_exp ON warnings (mc_uuid, expires_at);

CREATE TABLE IF NOT EXISTS mutes (
    mc_uuid VARCHAR(36) PRIMARY KEY,
    reason TEXT NOT NULL,
    issued_by VARCHAR(64) NOT NULL,
    created_at BIGINT NOT NULL,
    expires_at BIGINT,
    active BOOLEAN NOT NULL DEFAULT TRUE
);
CREATE INDEX IF NOT EXISTS idx_mutes_active ON mutes (active, expires_at);

CREATE TABLE IF NOT EXISTS ban_reviews (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    mc_uuid VARCHAR(36) NOT NULL,
    trigger_warning_id BIGINT NOT NULL,
    evidence_json TEXT NOT NULL,
    discord_message_id VARCHAR(32),
    status VARCHAR(16) NOT NULL,
    decided_by VARCHAR(64),
    decided_source VARCHAR(16),
    decided_at BIGINT,
    ban_applied BOOLEAN NOT NULL DEFAULT FALSE
);
CREATE INDEX IF NOT EXISTS idx_ban_reviews_status ON ban_reviews (status);

CREATE TABLE IF NOT EXISTS containers (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    world VARCHAR(64) NOT NULL,
    x INT NOT NULL,
    y INT NOT NULL,
    z INT NOT NULL,
    owner_uuid VARCHAR(36) NOT NULL,
    access_mode VARCHAR(16) NOT NULL DEFAULT 'PRIVATE',
    created_at BIGINT NOT NULL,
    updated_at BIGINT NOT NULL,
    UNIQUE (world, x, y, z)
);

CREATE TABLE IF NOT EXISTS container_trust (
    container_id BIGINT NOT NULL,
    trusted_uuid VARCHAR(36) NOT NULL,
    added_by VARCHAR(36) NOT NULL,
    added_at BIGINT NOT NULL,
    PRIMARY KEY (container_id, trusted_uuid)
);

CREATE TABLE IF NOT EXISTS container_access_log (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    container_id BIGINT NOT NULL,
    actor_uuid VARCHAR(36) NOT NULL,
    action VARCHAR(32) NOT NULL,
    created_at BIGINT NOT NULL
);

CREATE TABLE IF NOT EXISTS ip_hashes (
    mc_uuid VARCHAR(36) NOT NULL,
    ip_hmac VARCHAR(64) NOT NULL,
    first_seen BIGINT NOT NULL,
    last_seen BIGINT NOT NULL,
    PRIMARY KEY (mc_uuid, ip_hmac)
);
CREATE INDEX IF NOT EXISTS idx_ip_hashes_hmac ON ip_hashes (ip_hmac);
CREATE INDEX IF NOT EXISTS idx_ip_hashes_last_seen ON ip_hashes (last_seen);

CREATE TABLE IF NOT EXISTS alt_allowlist (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    uuid_a VARCHAR(36) NOT NULL,
    uuid_b VARCHAR(36) NOT NULL,
    note TEXT,
    added_by VARCHAR(64) NOT NULL,
    created_at BIGINT NOT NULL
);

CREATE TABLE IF NOT EXISTS scheduled_announcements (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    category VARCHAR(32) NOT NULL,
    payload_json TEXT NOT NULL,
    target_discord VARCHAR(32),
    target_ingame BOOLEAN NOT NULL DEFAULT FALSE,
    role_ping VARCHAR(32),
    scheduled_for BIGINT NOT NULL,
    created_by VARCHAR(64) NOT NULL,
    status VARCHAR(16) NOT NULL DEFAULT 'PENDING'
);
CREATE INDEX IF NOT EXISTS idx_sched_ann_status ON scheduled_announcements (status, scheduled_for);

CREATE TABLE IF NOT EXISTS audit_log (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    actor_uuid VARCHAR(64) NOT NULL,
    actor_name VARCHAR(64) NOT NULL,
    source VARCHAR(16) NOT NULL,
    action VARCHAR(64) NOT NULL,
    target VARCHAR(128),
    details TEXT,
    created_at BIGINT NOT NULL
);
