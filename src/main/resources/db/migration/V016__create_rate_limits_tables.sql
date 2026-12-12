CREATE TABLE rate_limits (
    namespace TEXT NOT NULL,
    key TEXT NOT NULL,
    count INT NOT NULL DEFAULT 0,
    window_start TIMESTAMPTZ NOT NULL,
    created_at TIMESTAMPTZ NOT NULL  DEFAULT NOW(),
    PRIMARY KEY (namespace, key)
);