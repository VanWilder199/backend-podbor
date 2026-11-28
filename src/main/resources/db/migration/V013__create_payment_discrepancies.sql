CREATE TABLE payment_discrepancies (
 id BIGSERIAL PRIMARY KEY,
 purchase_id UUID NULL REFERENCES purchases(id),
 bepaid_uid TEXT NOT NULL,
 tracking_id TEXT NULL,
 source TEXT NOT NULL,
 kind TEXT NOT NULL,
 expected_amount BIGINT NULL,
 expected_currency TEXT NULL,
 expected_status TEXT NULL,
 actual_amount BIGINT NULL,
 actual_currency TEXT NULL,
 actual_status TEXT NULL,
 created_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);