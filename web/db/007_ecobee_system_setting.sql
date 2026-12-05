-- System Setting (heat / cool / auto / off) from the Ecobee portal export.
-- Distinct from system_mode, which is the equipment status used by
-- migration 005 (heatStage1On, compressorCoolOff, …).
-- Additive: existing rows stay null until a file that has the column is imported.
-- Apply on a preview/dev branch first. Production needs a backup and an explicit OK.

ALTER TABLE ecobee_samples
  ADD COLUMN IF NOT EXISTS system_setting text;
