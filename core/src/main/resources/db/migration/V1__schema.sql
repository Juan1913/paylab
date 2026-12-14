CREATE TABLE merchants (
  id text PRIMARY KEY, name text NOT NULL, key_id text NOT NULL UNIQUE, key_hash text NOT NULL,
  webhook_url text NOT NULL, webhook_secret_enc text NOT NULL, return_hosts text NOT NULL,
  created_at timestamptz NOT NULL DEFAULT now());
CREATE TABLE payment_sessions (
  id text PRIMARY KEY, merchant_id text NOT NULL REFERENCES merchants(id), reference text NOT NULL,
  amount bigint NOT NULL CHECK (amount > 0), currency char(3) NOT NULL, status text NOT NULL,
  return_url text NOT NULL, cancel_url text, expires_at timestamptz NOT NULL,
  created_at timestamptz NOT NULL DEFAULT now(), updated_at timestamptz NOT NULL DEFAULT now());
CREATE INDEX ON payment_sessions (merchant_id, created_at);
CREATE INDEX ON payment_sessions (status, expires_at);
CREATE TABLE idempotency_keys (
  merchant_id text NOT NULL, idem_key text NOT NULL, request_hash text NOT NULL,
  response_body text, created_at timestamptz NOT NULL DEFAULT now(), PRIMARY KEY (merchant_id, idem_key));
CREATE TABLE card_tokens (
  token text PRIMARY KEY, pan_enc text NOT NULL, exp_enc text NOT NULL, fingerprint text NOT NULL,
  bin text NOT NULL, last4 text NOT NULL, brand text NOT NULL, created_at timestamptz NOT NULL DEFAULT now());
CREATE INDEX ON card_tokens (fingerprint);
CREATE TABLE payment_attempts (
  id text PRIMARY KEY, session_id text NOT NULL REFERENCES payment_sessions(id), token text, bin text, last4 text,
  brand text, fingerprint text, src_ip text, user_agent text, three_ds text NOT NULL DEFAULT 'none',
  otp_tries int NOT NULL DEFAULT 0, response_code text, auth_code text, rrn text, result text NOT NULL,
  created_at timestamptz NOT NULL DEFAULT now());
CREATE INDEX ON payment_attempts (session_id);
CREATE INDEX ON payment_attempts (src_ip, created_at);
CREATE INDEX ON payment_attempts (fingerprint, created_at);
CREATE TABLE webhook_events (
  id text PRIMARY KEY, merchant_id text NOT NULL, session_id text NOT NULL, type text NOT NULL, body text NOT NULL,
  status text NOT NULL DEFAULT 'PENDING', attempts int NOT NULL DEFAULT 0, next_attempt_at timestamptz NOT NULL DEFAULT now(),
  last_http int, created_at timestamptz NOT NULL DEFAULT now());
CREATE INDEX ON webhook_events (status, next_attempt_at);
CREATE TABLE ledger_entries (
  id bigserial PRIMARY KEY, session_id text NOT NULL, account text NOT NULL,
  debit bigint NOT NULL DEFAULT 0, credit bigint NOT NULL DEFAULT 0, currency char(3) NOT NULL,
  created_at timestamptz NOT NULL DEFAULT now());
CREATE TABLE fraud_decisions (
  id bigserial PRIMARY KEY, session_id text, src_ip text, rule text NOT NULL, action text NOT NULL,
  created_at timestamptz NOT NULL DEFAULT now());
CREATE TABLE audit_log (
  id bigserial PRIMARY KEY, actor text, action text NOT NULL, resource text, result text, src_ip text,
  ts timestamptz NOT NULL DEFAULT now());
