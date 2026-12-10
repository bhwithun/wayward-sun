/**
 * Load an Ecobee 5-minute export into ecobee_samples.
 *
 * Re-runnable: rows upsert on sampled_at, so a later export can correct or
 * extend the table. Blank indoor temperatures are skipped. Setpoints that are
 * blank or "off" are stored as null.
 *
 *   DATABASE_URL=postgres://... ECOBEE_BRANCH_ID=br-... \
 *     node scripts/import-ecobee.mjs path/to/ecobee_5min_all.csv
 *
 * Refuses to write unless neon.branch_id matches ECOBEE_BRANCH_ID.
 * Production branch br-green-wind-b4v3k3gk also requires
 * ECOBEE_CONFIRM_PRODUCTION=backup-done, and only after a backup.
 * Applies web/db/004_ecobee.sql, 005_ecobee_runtime.sql, 007_ecobee_system_setting.sql, and
 * 008_ecobee_phase.sql before the upsert. Calendar Event and Program Mode feed the generated
 * phase column (home / away / sleep); exports without those columns leave them as they are.
 */
import { readFileSync } from "node:fs";
import { dirname, resolve } from "node:path";
import { fileURLToPath } from "node:url";
import { neon } from "@neondatabase/serverless";
import { parseEcobeeCsv } from "./ecobee-csv.mjs";

const PROD_BRANCH_ID = "br-green-wind-b4v3k3gk";
const BATCH = 2000;
const here = dirname(fileURLToPath(import.meta.url));

const csvPath = process.argv[2];
if (!csvPath) {
  console.error("Usage: node scripts/import-ecobee.mjs <ecobee.csv>");
  process.exit(1);
}
const databaseUrl = process.env.DATABASE_URL;
const expectedBranch = process.env.ECOBEE_BRANCH_ID;
if (!databaseUrl) {
  console.error("DATABASE_URL is required.");
  process.exit(1);
}
if (!expectedBranch) {
  console.error("Set ECOBEE_BRANCH_ID to the Neon branch you intend to write.");
  process.exit(1);
}

const sql = neon(databaseUrl);
const branchRows = await sql`SELECT current_setting('neon.branch_id', true) AS branch_id`;
const actualBranch = branchRows[0]?.branch_id ?? "";
if (!actualBranch) {
  console.error("This database did not report neon.branch_id. Refusing to write.");
  process.exit(1);
}
if (actualBranch !== expectedBranch) {
  console.error(`Connected branch ${actualBranch} does not match ECOBEE_BRANCH_ID.`);
  process.exit(1);
}
if (actualBranch === PROD_BRANCH_ID && process.env.ECOBEE_CONFIRM_PRODUCTION !== "backup-done") {
  console.error(
    "Refusing to write the production branch. Take a backup, then set ECOBEE_CONFIRM_PRODUCTION=backup-done."
  );
  process.exit(1);
}

for (const file of ["004_ecobee.sql", "005_ecobee_runtime.sql", "007_ecobee_system_setting.sql", "008_ecobee_phase.sql"]) {
  const migration = readFileSync(resolve(here, "../db", file), "utf8");
  const statement = migration
    .split("\n")
    .filter((line) => !line.trim().startsWith("--"))
    .join("\n")
    .trim();
  if (statement) await sql.query(statement);
}

const rows = parseEcobeeCsv(readFileSync(csvPath, "utf8"));
const hasRuntime = rows.hasRuntime === true;
const hasPhase = rows.hasPhase === true;
let written = 0;
for (let offset = 0; offset < rows.length; offset += BATCH) {
  const batch = rows.slice(offset, offset + BATCH);
  await sql`
    INSERT INTO ecobee_samples (
      sampled_at, indoor_f, cool_set_f, heat_set_f, system_mode, system_setting,
      heat_pump_sec, aux_heat_sec, cool_sec, fan_sec, outdoor_f, calendar_event, program_mode
    )
    SELECT * FROM unnest(
      ${batch.map((row) => row.sampledAt)}::timestamptz[],
      ${batch.map((row) => row.indoorF)}::float8[],
      ${batch.map((row) => row.coolSetF)}::float8[],
      ${batch.map((row) => row.heatSetF)}::float8[],
      ${batch.map((row) => row.systemMode)}::text[],
      ${batch.map((row) => row.systemSetting)}::text[],
      ${batch.map((row) => row.heatPumpSec)}::int[],
      ${batch.map((row) => row.auxHeatSec)}::int[],
      ${batch.map((row) => row.coolSec)}::int[],
      ${batch.map((row) => row.fanSec)}::int[],
      ${batch.map((row) => row.outdoorF)}::float8[],
      ${batch.map((row) => row.calendarEvent)}::text[],
      ${batch.map((row) => row.programMode)}::text[]
    ) AS t(
      sampled_at, indoor_f, cool_set_f, heat_set_f, system_mode, system_setting,
      heat_pump_sec, aux_heat_sec, cool_sec, fan_sec, outdoor_f, calendar_event, program_mode
    )
    ON CONFLICT (sampled_at) DO UPDATE SET
      indoor_f = EXCLUDED.indoor_f,
      cool_set_f = EXCLUDED.cool_set_f,
      heat_set_f = EXCLUDED.heat_set_f,
      system_mode = EXCLUDED.system_mode,
      system_setting = EXCLUDED.system_setting,
      heat_pump_sec = CASE WHEN ${hasRuntime}::boolean THEN EXCLUDED.heat_pump_sec ELSE ecobee_samples.heat_pump_sec END,
      aux_heat_sec = CASE WHEN ${hasRuntime}::boolean THEN EXCLUDED.aux_heat_sec ELSE ecobee_samples.aux_heat_sec END,
      cool_sec = CASE WHEN ${hasRuntime}::boolean THEN EXCLUDED.cool_sec ELSE ecobee_samples.cool_sec END,
      fan_sec = CASE WHEN ${hasRuntime}::boolean THEN EXCLUDED.fan_sec ELSE ecobee_samples.fan_sec END,
      outdoor_f = CASE WHEN ${hasRuntime}::boolean THEN EXCLUDED.outdoor_f ELSE ecobee_samples.outdoor_f END,
      calendar_event = CASE WHEN ${hasPhase}::boolean THEN EXCLUDED.calendar_event ELSE ecobee_samples.calendar_event END,
      program_mode = CASE WHEN ${hasPhase}::boolean THEN EXCLUDED.program_mode ELSE ecobee_samples.program_mode END
  `;
  written += batch.length;
  if (written % 10000 === 0 || written === rows.length) {
    console.log(`upserted ${written} / ${rows.length}`);
  }
}
console.log(`Done. ${written} samples on branch ${actualBranch}.`);
