-- Group access: requests to join groups, one row each (GRP-13). Until this release they were one
-- JSON document (dsp_document 'group-access-requests'), read whole and written whole on every
-- change; the API imports that document into this table at startup and removes it. seq keeps the
-- order the requests were made in. group_key is the SHA-256 of the normalized group DN (DNs can be
-- longer than an index row allows), so a group's requests are found whatever the DN's spelling.
CREATE TABLE dsp_access_request (
  seq BIGSERIAL NOT NULL,
  id VARCHAR(100) NOT NULL,
  definition_id VARCHAR(200) NOT NULL,
  group_key CHAR(64) NOT NULL,
  group_dn TEXT NOT NULL,
  group_name TEXT,
  requester TEXT NOT NULL,
  requester_dn TEXT,
  requester_name TEXT,
  member TEXT,
  reason TEXT,
  status VARCHAR(20) NOT NULL,
  created_at TIMESTAMPTZ NOT NULL,
  decided_at TIMESTAMPTZ,
  decided_by TEXT,
  decided_by_name TEXT,
  note TEXT,
  expired_after_days INTEGER,
  until VARCHAR(10),
  granted_until VARCHAR(10),
  governance_id TEXT,
  governance_state TEXT,
  CONSTRAINT dsp_access_request_pk PRIMARY KEY (id)
);
-- One open request per requester and group: two replicas can't both record the same request.
CREATE UNIQUE INDEX dsp_access_request_open ON dsp_access_request (requester, definition_id, group_key) WHERE status = 'pending';
CREATE INDEX dsp_access_request_pending ON dsp_access_request (seq) WHERE status = 'pending';
CREATE INDEX dsp_access_request_requester ON dsp_access_request (requester, seq);
CREATE INDEX dsp_access_request_group ON dsp_access_request (group_key);
