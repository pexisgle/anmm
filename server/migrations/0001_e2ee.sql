PRAGMA foreign_keys = ON;

CREATE TABLE accounts (
  owner_id TEXT PRIMARY KEY,
  key_id TEXT NOT NULL,
  signing_public TEXT NOT NULL,
  mcp_epoch INTEGER NOT NULL DEFAULT 0
);
-- Pending devices intentionally have no account FK.
CREATE TABLE devices (
  id TEXT PRIMARY KEY,
  owner_id TEXT NOT NULL,
  token_hash TEXT NOT NULL UNIQUE,
  state TEXT NOT NULL DEFAULT 'pending' CHECK(state IN ('pending','active')),
  revoked INTEGER NOT NULL DEFAULT 0 CHECK(revoked IN (0,1))
);
CREATE INDEX device_owner ON devices(owner_id,state,revoked);
CREATE TABLE enrollments (
  id TEXT PRIMARY KEY,
  owner_id TEXT NOT NULL,
  device_id TEXT NOT NULL UNIQUE REFERENCES devices(id),
  challenge TEXT NOT NULL,
  expires INTEGER NOT NULL,
  state TEXT NOT NULL DEFAULT 'pending' CHECK(state IN ('pending','approved','completed','cancelled','expired')),
  ciphertext TEXT,
  completion_marker TEXT
);
CREATE INDEX enrollment_expiry ON enrollments(state,expires);
CREATE TRIGGER enrollment_terminal AFTER UPDATE OF state ON enrollments
WHEN NEW.state IN ('completed','cancelled','expired') BEGIN
  UPDATE enrollments SET ciphertext=NULL WHERE id=NEW.id;
  UPDATE devices SET state='active' WHERE id=NEW.device_id AND NEW.state='completed';
  UPDATE devices SET revoked=1 WHERE id=NEW.device_id AND NEW.state IN ('cancelled','expired');
END;
CREATE TABLE records (
  owner_id TEXT NOT NULL REFERENCES accounts(owner_id),
  kind TEXT NOT NULL CHECK(kind IN ('notification','task','memo','alarm','location','question','report','device')),
  id TEXT NOT NULL,
  version INTEGER NOT NULL CHECK(version>0),
  mutation_id TEXT NOT NULL,
  ciphertext TEXT NOT NULL,
  fingerprint TEXT NOT NULL,
  write_marker TEXT NOT NULL,
  PRIMARY KEY(owner_id,kind,id)
);
CREATE TABLE changes (
  seq INTEGER PRIMARY KEY AUTOINCREMENT,
  owner_id TEXT NOT NULL,
  kind TEXT NOT NULL,
  id TEXT NOT NULL,
  version INTEGER NOT NULL,
  mutation_id TEXT NOT NULL,
  ciphertext TEXT NOT NULL,
  fingerprint TEXT NOT NULL,
  UNIQUE(owner_id,mutation_id)
);
CREATE INDEX change_owner_seq ON changes(owner_id,seq);
CREATE TRIGGER record_insert AFTER INSERT ON records BEGIN
  INSERT INTO changes(owner_id,kind,id,version,mutation_id,ciphertext,fingerprint)
  VALUES(NEW.owner_id,NEW.kind,NEW.id,NEW.version,NEW.mutation_id,NEW.ciphertext,NEW.fingerprint);
END;
CREATE TRIGGER record_update AFTER UPDATE ON records BEGIN
  INSERT INTO changes(owner_id,kind,id,version,mutation_id,ciphertext,fingerprint)
  VALUES(NEW.owner_id,NEW.kind,NEW.id,NEW.version,NEW.mutation_id,NEW.ciphertext,NEW.fingerprint);
END;
CREATE TABLE commands (
  id TEXT NOT NULL,
  owner_id TEXT NOT NULL REFERENCES accounts(owner_id),
  device_id TEXT NOT NULL REFERENCES devices(id),
  ciphertext TEXT NOT NULL,
  state TEXT NOT NULL DEFAULT 'pending' CHECK(state IN ('pending','claimed','done')),
  lease_until INTEGER NOT NULL DEFAULT 0,
  claim_hash TEXT,
  PRIMARY KEY(owner_id,id)
);
CREATE INDEX command_device_state ON commands(owner_id,device_id,state);
CREATE TRIGGER command_target BEFORE INSERT ON commands BEGIN
  SELECT RAISE(ABORT,'command_reused') WHERE EXISTS(SELECT 1 FROM commands WHERE owner_id=NEW.owner_id AND id=NEW.id
    AND (device_id!=NEW.device_id OR ciphertext!=NEW.ciphertext));
  SELECT RAISE(ABORT,'device_not_found') WHERE NOT EXISTS(SELECT 1 FROM devices WHERE id=NEW.device_id
    AND owner_id=NEW.owner_id AND state='active');
  -- A revoked target may only reach this trigger to check an existing exact
  -- command replay; INSERT OR IGNORE then leaves its delivery state unchanged.
  SELECT RAISE(ABORT,'device_not_found') WHERE NOT EXISTS(SELECT 1 FROM devices WHERE id=NEW.device_id AND revoked=0)
    AND NOT EXISTS(SELECT 1 FROM commands WHERE owner_id=NEW.owner_id AND id=NEW.id);
END;
CREATE TABLE auth_flows (
  id TEXT PRIMARY KEY, purpose TEXT NOT NULL, owner_id TEXT, expires INTEGER NOT NULL,
  consumed TEXT, data TEXT NOT NULL
);
CREATE TABLE connections (
  id TEXT PRIMARY KEY,
  owner_id TEXT NOT NULL REFERENCES accounts(owner_id),
  expires INTEGER NOT NULL,
  browser_hash TEXT NOT NULL,
  challenge TEXT NOT NULL,
  state TEXT NOT NULL DEFAULT 'pending',
  oauth_request TEXT NOT NULL
);
