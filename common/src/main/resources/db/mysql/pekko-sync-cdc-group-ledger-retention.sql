-- Group-ledger retention must be possible, or the ledger is unbounded.
--
-- Background (measured, 2026-12-09): the group ledger's primary key is a random SHA-256 digest, so every
-- inserted row lands on a different B+tree leaf page. With the benchmark instance's 128 MB
-- `innodb_buffer_pool_size`, 277 rows with sequential keys cost 10 ms while the same 277 rows with random
-- digest keys cost 192 ms -- a 19x difference that is purely page locality once the table outgrows the pool.
--
-- A deployment had both `ledger-retention-minutes = 60` configured and a `BEFORE DELETE` trigger that raises
-- SQLSTATE 45000 'ledger immutable'. The application's DELETE therefore never removed a single row, the
-- failure was swallowed, and the ledger reached 730,405 rows / 1,350 MB with 100% of rows past retention.
--
-- Resolution: keep tamper protection (a ledger row's evidence must never change) but allow the retention path
-- to delete, because deletion is a lifecycle operation bounded by configuration, not tampering. The safety
-- contract is unchanged and remains the operator's responsibility:
--
--     ledger-retention-minutes  >=  the longest window in which a table may stay un-replayed
--
-- If a table can be down for 24 hours, retention must be >= 1440 minutes; expiring evidence inside that window
-- would remove the proof that a group was already applied.
--
-- Apply this only after deciding that retention is enabled. To keep a ledger permanently immutable instead,
-- leave the trigger in place and set `ledger-retention-minutes = 0` deliberately -- the worker now logs a WARN
-- and exposes `cdc_ledger_trim_failed_total` when the trigger refuses its deletes, so the choice is visible
-- instead of silent.

-- 1. Tamper protection stays.
DROP TRIGGER IF EXISTS pekko_ledger_no_update;
CREATE TRIGGER pekko_ledger_no_update
BEFORE UPDATE ON pekko_sync_cdc_group_ledger
FOR EACH ROW
SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'ledger evidence is immutable';

-- 2. Retention must be able to delete. Without this, `ledger-retention-minutes` is inert, the table grows
--    without bound, and the digest primary key turns into a per-insert random page fault.
DROP TRIGGER IF EXISTS pekko_ledger_no_delete;
