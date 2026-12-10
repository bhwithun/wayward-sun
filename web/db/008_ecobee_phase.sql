-- Thermostat phase for the setpoint colors (Home / Away / Sleep).
-- calendar_event and program_mode are the raw "Calendar Event" and "Program Mode"
-- columns of the Ecobee portal export. phase is derived from them in one place:
--   away  = Calendar Event contains "away" (smartAway, away, and their
--           (SmartRecovery) variants), or Program Mode is Away. Events win.
--   sleep = Program Mode is Sleep.
--   home  = everything else (Home, Afternoons, blank).
-- phase stays null while both raw columns are null (rows no export has covered yet).
-- Additive and idempotent. Adding the generated column rewrites the table once
-- (about 140k rows). Apply on a preview/dev branch first. Production needs a
-- backup and an explicit OK. Then re-run import-ecobee.mjs over the raw exports
-- to fill the raw columns on existing rows.

ALTER TABLE ecobee_samples
  ADD COLUMN IF NOT EXISTS calendar_event text,
  ADD COLUMN IF NOT EXISTS program_mode text,
  ADD COLUMN IF NOT EXISTS phase text GENERATED ALWAYS AS (
    CASE
      WHEN calendar_event IS NULL AND program_mode IS NULL THEN NULL
      WHEN calendar_event ILIKE '%away%' OR program_mode ILIKE 'away' THEN 'away'
      WHEN program_mode ILIKE 'sleep' THEN 'sleep'
      ELSE 'home'
    END
  ) STORED;
