-- Preserve metadata for old retries while deleting historical encrypted bodies.
CREATE TABLE retired_records (
  owner_id TEXT NOT NULL REFERENCES accounts(owner_id),
  kind TEXT NOT NULL CHECK(kind IN ('task','notification')),
  id TEXT NOT NULL,
  PRIMARY KEY(owner_id,kind,id)
);
CREATE TABLE retired_mutations (
  owner_id TEXT NOT NULL REFERENCES accounts(owner_id),
  mutation_id TEXT NOT NULL,
  kind TEXT NOT NULL,
  id TEXT NOT NULL,
  fingerprint TEXT NOT NULL,
  PRIMARY KEY(owner_id,mutation_id)
);
CREATE INDEX change_record ON changes(owner_id,kind,id);
CREATE INDEX auth_flow_expiry ON auth_flows(expires);
CREATE INDEX connection_expiry ON connections(expires);

-- Callers already clear ciphertext on terminal transitions. Keep the trigger
-- as a safeguard for direct SQL without rewriting an already cleared row.
DROP TRIGGER enrollment_terminal;
CREATE TRIGGER enrollment_terminal AFTER UPDATE OF state ON enrollments
WHEN NEW.state IN ('completed','cancelled','expired') BEGIN
  UPDATE enrollments SET ciphertext=NULL WHERE id=NEW.id AND ciphertext IS NOT NULL;
  UPDATE devices SET state='active' WHERE id=NEW.device_id AND NEW.state='completed';
  UPDATE devices SET revoked=1 WHERE id=NEW.device_id AND NEW.state IN ('cancelled','expired');
END;
