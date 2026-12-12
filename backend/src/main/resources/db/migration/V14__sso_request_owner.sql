-- Pending single sign-on requests: which client started each (its address, or its /64 for IPv6),
-- so that when the table is full the oldest request of the client holding the most goes, rather
-- than every new sign-on being refused. Rows written by a replica not yet upgraded get ''.
ALTER TABLE dsp_sso_request ADD COLUMN owner_key VARCHAR(100) NOT NULL DEFAULT '';
CREATE INDEX dsp_sso_request_owner ON dsp_sso_request (owner_key, expires_at);
