-- Mapa de identificadores externos de cada proveedor (ids de pago, tokens, order ids...) hacia la sesion canonica.
CREATE TABLE provider_refs (
  profile text NOT NULL, kind text NOT NULL, ref text NOT NULL,
  session_id text NOT NULL REFERENCES payment_sessions(id), merchant_id text NOT NULL,
  data text, created_at timestamptz NOT NULL DEFAULT now(),
  PRIMARY KEY (profile, kind, ref));
CREATE INDEX ON provider_refs (session_id, profile, kind);
CREATE INDEX ON provider_refs (merchant_id, profile, kind, created_at);
