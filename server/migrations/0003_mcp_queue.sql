CREATE TABLE mcp_queue_keys (
  owner_id TEXT PRIMARY KEY REFERENCES accounts(owner_id),
  account_key_id TEXT NOT NULL,
  key_id TEXT NOT NULL,
  public_key TEXT NOT NULL,
  wrapped_private TEXT NOT NULL,
  signature TEXT NOT NULL,
  enabled INTEGER NOT NULL DEFAULT 1 CHECK(enabled IN (0,1)),
  revision INTEGER NOT NULL DEFAULT 1
);
CREATE TABLE mcp_queue (
  seq INTEGER PRIMARY KEY AUTOINCREMENT,
  owner_id TEXT NOT NULL REFERENCES accounts(owner_id),
  operation_id TEXT NOT NULL,
  fingerprint TEXT NOT NULL,
  tool TEXT,
  target_kind TEXT,
  target_id TEXT,
  state TEXT NOT NULL CHECK(state IN ('queued','running','succeeded','failed','cancelled','expired')),
  created_at INTEGER NOT NULL,
  expires_at INTEGER NOT NULL,
  epoch INTEGER NOT NULL,
  scopes TEXT NOT NULL,
  key_id TEXT NOT NULL,
  ciphertext TEXT,
  cipher_bytes INTEGER NOT NULL DEFAULT 0,
  device_id TEXT,
  claim_hash TEXT,
  lease_until INTEGER NOT NULL DEFAULT 0,
  not_before INTEGER NOT NULL DEFAULT 0,
  finished_at INTEGER,
  error TEXT,
  record_id TEXT,
  record_version INTEGER,
  UNIQUE(owner_id,operation_id)
);
CREATE INDEX mcp_queue_pending ON mcp_queue(owner_id,seq) WHERE state IN ('queued','running');
CREATE INDEX mcp_queue_recent ON mcp_queue(owner_id,seq DESC) WHERE tool IS NOT NULL;
CREATE INDEX mcp_queue_expiry ON mcp_queue(expires_at) WHERE ciphertext IS NOT NULL;
CREATE INDEX mcp_queue_finished ON mcp_queue(finished_at) WHERE tool IS NOT NULL AND finished_at IS NOT NULL;
