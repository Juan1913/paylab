-- Perfiles de proveedor: cada comercio pertenece a un perfil (generic, placetopay, ...).
ALTER TABLE merchants ALTER COLUMN key_id DROP NOT NULL;
ALTER TABLE merchants ALTER COLUMN key_hash DROP NOT NULL;
ALTER TABLE merchants ADD COLUMN profile text NOT NULL DEFAULT 'generic';
ALTER TABLE merchants ADD COLUMN lookup_key text;        -- login / llave publica / id del proveedor, para autenticar
ALTER TABLE merchants ADD COLUMN profile_config text;    -- JSON cifrado con las credenciales propias del perfil
CREATE UNIQUE INDEX merchants_profile_lookup ON merchants(profile, lookup_key) WHERE lookup_key IS NOT NULL;
ALTER TABLE webhook_events ALTER COLUMN body DROP NOT NULL;
ALTER TABLE webhook_events ADD COLUMN payload text;      -- instantanea canonica del evento (JSON)
ALTER TABLE webhook_events ADD COLUMN profile text NOT NULL DEFAULT 'generic';
