-- Apply only after draining all pre-fence writers and cleaners and checking
-- group_id matches the canonical ledger schema. Never downgrade a retired scope.
-- This is a separate migration: no legacy receipts are backfilled or expired.
-- Keep both tables and the ledger in the same InnoDB backup/restore boundary.
CREATE TABLE IF NOT EXISTS pekko_sync_cdc_ledger_floor (
  scope_id CHAR(64) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
  applied_seq BIGINT NOT NULL DEFAULT 0
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS pekko_sync_cdc_ledger_positions (
  group_id VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
  scope_id CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  upper_seq BIGINT NOT NULL,
  INDEX idx_scope_upper (scope_id, upper_seq),
  FOREIGN KEY (group_id) REFERENCES pekko_sync_cdc_group_ledger(group_id) ON DELETE CASCADE,
  FOREIGN KEY (scope_id) REFERENCES pekko_sync_cdc_ledger_floor(scope_id)
) ENGINE=InnoDB;

-- 1. Tamper protection stays.
DROP TRIGGER IF EXISTS pekko_ledger_no_update;
CREATE TRIGGER pekko_ledger_no_update
BEFORE UPDATE ON pekko_sync_cdc_group_ledger
FOR EACH ROW
SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'ledger evidence is immutable';

-- 2. Retention must be able to delete. Without this, `ledger-retention-minutes` is inert, the table grows
--    without bound, and the digest primary key turns into a per-insert random page fault.
DROP TRIGGER IF EXISTS pekko_ledger_no_delete;
