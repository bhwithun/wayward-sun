import { combinedPoints, demoActualPeriods, type SnapshotBody } from "./demo";
import { draftsFromSnapshot, type WeatherHour } from "./drafts";
import { sql } from "./db";
import { detroitDayBounds, homeKwFromWh, isMissingHouseTable, kwhFromWh } from "./house";
import { METER_ACTUAL_SOURCE, type IntervalDraft } from "./merge";
import type { SunDay } from "./weather";

const DAILY_LIMIT = 10;

type StateRow = {
  resource_id: string;
  fetched_at: string | null;
  source: string | null;
  requests_day: string | null;
  requests_used: number;
  auto_fetches_used: number;
  actuals_fetches_used: number | null;
  forecast_slot: string | null;
  actuals_slot: string | null;
  actuals_fetched_at: string | null;
  message: string | null;
  forecasts: SnapshotBody["forecasts"] | null;
  actuals: SnapshotBody["actuals"] | null;
  weather_fetched_at: string | null;
};

/** Postgres `date` values may arrive as a Date. `String(date).slice(0, 10)` is "Thu Oct 01". */
export function isoDate(value: unknown): string {
  if (value == null || value === "") return "";
  if (value instanceof Date) {
    return Number.isNaN(value.getTime()) ? "" : value.toISOString().slice(0, 10);
  }
  const text = String(value);
  const prefix = /^(\d{4}-\d{2}-\d{2})/.exec(text);
  if (prefix) return prefix[1];
  const parsed = new Date(text);
  return Number.isNaN(parsed.getTime()) ? "" : parsed.toISOString().slice(0, 10);
}

export async function loadState(): Promise<SnapshotBody | null> {
  const rows = await sql()`
    SELECT resource_id, fetched_at, source, requests_day, requests_used,
           auto_fetches_used, actuals_fetches_used, forecast_slot, actuals_slot,
           actuals_fetched_at, message, forecasts, actuals, weather_fetched_at
    FROM fetch_state
    WHERE id = 1
  `;
  const row = rows[0] as StateRow | undefined;
  if (!row) return null;
  return {
    resourceId: row.resource_id,
    fetchedAt: row.fetched_at ? new Date(row.fetched_at).toISOString() : null,
    source: row.source || "empty",
    forecasts: asJson<SnapshotBody["forecasts"]>(row.forecasts) ?? { forecasts: [] },
    actuals: asJson<SnapshotBody["actuals"]>(row.actuals) ?? { estimated_actuals: [] },
    requestsDay: isoDate(row.requests_day),
    requestsUsed: row.requests_used ?? 0,
    autoFetchesUsed: row.auto_fetches_used ?? 0,
    actualsFetchesUsed: row.actuals_fetches_used ?? 0,
    forecastSlot: row.forecast_slot,
    actualsSlot: row.actuals_slot,
    actualsFetchedAt: row.actuals_fetched_at
      ? new Date(row.actuals_fetched_at).toISOString()
      : null,
    message: row.message,
    weatherFetchedAt: row.weather_fetched_at
      ? new Date(row.weather_fetched_at).toISOString()
      : null,
  };
}

/** Drop sample-curve days so a later forecast pull cannot write them back. */
export function withoutDemoActuals(state: SnapshotBody): SnapshotBody {
  const periods = demoActualPeriods(
    state.actuals.estimated_actuals.map((row) => ({
      periodEnd: row.period_end,
      actualKw: Number(row.pv_estimate),
    }))
  );
  if (periods.length === 0) return state;
  const drop = new Set(periods.map((period) => Date.parse(period)));
  return {
    ...state,
    actuals: {
      estimated_actuals: state.actuals.estimated_actuals.filter(
        (row) => !drop.has(Date.parse(row.period_end))
      ),
    },
  };
}

export async function persistState(
  state: SnapshotBody,
  weather: { hours: WeatherHour[]; sun: SunDay[] } | null,
  now: Date
): Promise<void> {
  const stored = withoutDemoActuals(state);
  const drafts = draftsFromSnapshot(
    stored.actuals.estimated_actuals,
    stored.forecasts.forecasts,
    weather?.hours ?? null
  );
  const db = sql();
  await db`
    INSERT INTO fetch_state (
      id, resource_id, fetched_at, source, requests_day, requests_used,
      auto_fetches_used, actuals_fetches_used, forecast_slot, actuals_slot,
      actuals_fetched_at, message, forecasts, actuals, weather_fetched_at
    ) VALUES (
      1,
      ${stored.resourceId},
      ${stored.fetchedAt},
      ${stored.source},
      ${stored.requestsDay || null},
      ${stored.requestsUsed},
      ${stored.autoFetchesUsed},
      ${stored.actualsFetchesUsed},
      ${stored.forecastSlot},
      ${stored.actualsSlot},
      ${stored.actualsFetchedAt},
      ${stored.message},
      ${JSON.stringify(stored.forecasts)}::jsonb,
      ${JSON.stringify(stored.actuals)}::jsonb,
      ${stored.weatherFetchedAt}
    )
    ON CONFLICT (id) DO UPDATE SET
      resource_id = EXCLUDED.resource_id,
      fetched_at = EXCLUDED.fetched_at,
      source = EXCLUDED.source,
      requests_day = EXCLUDED.requests_day,
      requests_used = EXCLUDED.requests_used,
      auto_fetches_used = EXCLUDED.auto_fetches_used,
      actuals_fetches_used = EXCLUDED.actuals_fetches_used,
      forecast_slot = EXCLUDED.forecast_slot,
      actuals_slot = EXCLUDED.actuals_slot,
      actuals_fetched_at = EXCLUDED.actuals_fetched_at,
      message = EXCLUDED.message,
      forecasts = EXCLUDED.forecasts,
      actuals = EXCLUDED.actuals,
      weather_fetched_at = EXCLUDED.weather_fetched_at
  `;
  if (drafts.length > 0) await upsertIntervals(drafts, now);
  if (weather && weather.sun.length > 0) await upsertSun(weather.sun);
}

export async function upsertIntervals(drafts: IntervalDraft[], now: Date): Promise<void> {
  const periodEnd = drafts.map((d) => d.periodEnd);
  const actualKw = drafts.map((d) => d.actualKw);
  const actualSource = drafts.map((d) => d.actualSource ?? null);
  const forecastKw = drafts.map((d) => d.forecastKw);
  const periodHours = drafts.map((d) => d.periodHours);
  const tempF = drafts.map((d) => d.tempF);
  const precipPct = drafts.map((d) => d.precipPct);
  const rateBand = drafts.map((d) => d.rateBand);
  const importCents = drafts.map((d) => d.importCents);
  const outflowCents = drafts.map((d) => d.outflowCents);
  const nowIso = now.toISOString();
  const allowMeter = drafts.some((draft) => draft.actualSource === METER_ACTUAL_SOURCE) ? "1" : "0";
  await sql()`
    WITH allow AS (
      SELECT set_config('wayward.allow_meter', ${allowMeter}, true)
    )
    INSERT INTO intervals (
      period_end, actual_kw, actual_source, forecast_kw, period_hours, temp_f, precip_pct,
      rate_band, import_cents, outflow_cents, updated_at
    )
    SELECT
      t.period_end, t.actual_kw, t.actual_source, t.forecast_kw, t.period_hours, t.temp_f, t.precip_pct,
      t.rate_band, t.import_cents, t.outflow_cents, ${nowIso}::timestamptz
    FROM allow, unnest(
      ${periodEnd}::timestamptz[],
      ${actualKw}::float8[],
      ${actualSource}::text[],
      ${forecastKw}::float8[],
      ${periodHours}::float8[],
      ${tempF}::float8[],
      ${precipPct}::float8[],
      ${rateBand}::text[],
      ${importCents}::float8[],
      ${outflowCents}::float8[]
    ) AS t(
      period_end, actual_kw, actual_source, forecast_kw, period_hours, temp_f, precip_pct,
      rate_band, import_cents, outflow_cents
    )
    ON CONFLICT (period_end) DO UPDATE SET
      actual_kw = CASE
        WHEN intervals.actual_source = ${METER_ACTUAL_SOURCE}
         AND EXCLUDED.actual_source IS DISTINCT FROM ${METER_ACTUAL_SOURCE}
          THEN intervals.actual_kw
        ELSE COALESCE(EXCLUDED.actual_kw, intervals.actual_kw)
      END,
      actual_source = CASE
        WHEN intervals.actual_source = ${METER_ACTUAL_SOURCE}
         AND EXCLUDED.actual_source IS DISTINCT FROM ${METER_ACTUAL_SOURCE}
          THEN intervals.actual_source
        WHEN EXCLUDED.actual_kw IS NULL THEN intervals.actual_source
        ELSE COALESCE(EXCLUDED.actual_source, intervals.actual_source)
      END,
      forecast_kw = CASE
        WHEN EXCLUDED.forecast_kw IS NULL THEN intervals.forecast_kw
        WHEN intervals.period_end > ${nowIso}::timestamptz THEN EXCLUDED.forecast_kw
        ELSE COALESCE(intervals.forecast_kw, EXCLUDED.forecast_kw)
      END,
      period_hours = COALESCE(EXCLUDED.period_hours, intervals.period_hours),
      temp_f = COALESCE(EXCLUDED.temp_f, intervals.temp_f),
      precip_pct = COALESCE(EXCLUDED.precip_pct, intervals.precip_pct),
      rate_band = COALESCE(intervals.rate_band, EXCLUDED.rate_band),
      import_cents = COALESCE(intervals.import_cents, EXCLUDED.import_cents),
      outflow_cents = COALESCE(intervals.outflow_cents, EXCLUDED.outflow_cents),
      updated_at = now()
  `;
}

async function upsertSun(days: SunDay[]): Promise<void> {
  const day = days.map((d) => d.day);
  const sunrise = days.map((d) => d.sunrise);
  const sunset = days.map((d) => d.sunset);
  await sql()`
    INSERT INTO sun_days (day, sunrise, sunset)
    SELECT * FROM unnest(
      ${day}::date[],
      ${sunrise}::timestamptz[],
      ${sunset}::timestamptz[]
    ) AS t(day, sunrise, sunset)
    ON CONFLICT (day) DO UPDATE SET
      sunrise = EXCLUDED.sunrise,
      sunset = EXCLUDED.sunset
  `;
}

/**
 * Solcast snapshot for phones. House energy is not copied here: Live and the
 * widget already read `GET /history`, and that window covers the widget's
 * prior 48 hours, so a second copy of today's rows is not required.
 */
export function publicCache(snapshot: SnapshotBody) {
  return {
    resourceId: snapshot.resourceId,
    fetchedAt: snapshot.fetchedAt,
    source: snapshot.source,
    forecasts: snapshot.forecasts,
    actuals: snapshot.actuals,
    requestsDay: snapshot.requestsDay,
    requestsUsed: snapshot.requestsUsed,
    autoFetchesUsed: snapshot.autoFetchesUsed,
    actualsFetchesUsed: snapshot.actualsFetchesUsed,
    remainingRequests: Math.max(0, DAILY_LIMIT - (snapshot.requestsUsed || 0)),
    pointCount: combinedPoints(snapshot).length,
    message: snapshot.message,
  };
}

export type HistoryPoint = {
  periodEnd: string;
  actualKw: number | null;
  forecastKw: number | null;
  periodHours: number | null;
  tempF: number | null;
  precipPct: number | null;
  rateBand: string | null;
  importCents: number | null;
  outflowCents: number | null;
};

/**
 * Clear sample-curve actuals from `intervals` and from the snapshot.
 * Forecast kW for those periods stays, which is the running history.
 */
export async function scrubDemoActuals(state: SnapshotBody | null): Promise<SnapshotBody | null> {
  const rows = await sql()`
    SELECT period_end, actual_kw
    FROM intervals
    WHERE actual_kw IS NOT NULL
  `;
  const samples = (rows as Array<Record<string, unknown>>).map((row) => ({
    periodEnd: instantIso(row.period_end),
    actualKw: row.actual_kw == null ? null : Number(row.actual_kw),
  }));
  const periods = demoActualPeriods(samples);
  if (periods.length > 0) {
    await sql()`
      UPDATE intervals AS i
      SET actual_kw = NULL, actual_source = NULL, updated_at = now()
      FROM unnest(${periods}::timestamptz[]) AS d(period_end)
      WHERE i.period_end = d.period_end
    `;
  }
  if (!state) return null;
  const cleaned = withoutDemoActuals(state);
  if (cleaned !== state) await persistState(cleaned, null, new Date());
  return cleaned;
}

function instantIso(value: unknown): string {
  if (value instanceof Date) return value.toISOString();
  const ms = Date.parse(String(value));
  return Number.isNaN(ms) ? String(value) : new Date(ms).toISOString();
}

export type HistoryOptions = {
  /** Ecobee bucket size in minutes. Null or 5 or less returns the raw 5-minute rows. */
  ecobeeBucketMinutes?: number | null;
};

/**
 * Read-only. Demo-actual cleanup runs on `/cron` only, so a read never scans
 * every stored actual or loads the snapshot.
 */
export async function loadHistory(fromIso: string, toIso: string, options: HistoryOptions = {}) {
  const points = await sql()`
    SELECT period_end, actual_kw, forecast_kw, period_hours, temp_f, precip_pct,
           rate_band, import_cents, outflow_cents
    FROM intervals
    WHERE period_end >= ${fromIso}::timestamptz
      AND period_end < ${toIso}::timestamptz
    ORDER BY period_end
  `;
  const sun = await sql()`
    SELECT day, sunrise, sunset
    FROM sun_days
    WHERE sunrise < ${toIso}::timestamptz
      AND sunset >= ${fromIso}::timestamptz
    ORDER BY day
  `;
  return {
    points: (points as Array<Record<string, unknown>>).map(mapPoint),
    sun: (sun as Array<Record<string, unknown>>).map((row) => ({
      date: isoDate(row.day),
      sunrise: new Date(String(row.sunrise)).toISOString(),
      sunset: new Date(String(row.sunset)).toISOString(),
    })),
    ecobee:
      options.ecobeeBucketMinutes && options.ecobeeBucketMinutes > 5
        ? await loadEcobeeBuckets(fromIso, toIso, options.ecobeeBucketMinutes)
        : await loadEcobee(fromIso, toIso),
    ...(await loadHouse(fromIso, toIso)),
  };
}

export type HousePoint = { t: string; homeKw: number };

export type HouseDayPoint = {
  day: string;
  homeKwh: number;
  fromSolarKwh: number;
  hasHalfHour: boolean;
};

/**
 * Complete half-hours and Detroit daily totals.
 * Missing tables mean db/006_house_energy.sql has not been applied yet.
 * History still returns; both arrays are empty until then.
 */
export async function loadHouse(
  fromIso: string,
  toIso: string
): Promise<{ house: HousePoint[]; houseDays: HouseDayPoint[] }> {
  const house = await loadHouseSamples(fromIso, toIso);
  if (house == null) return { house: [], houseDays: [] };
  const houseDays = await loadHouseDays(fromIso, toIso);
  return { house, houseDays: houseDays ?? [] };
}

async function loadHouseSamples(fromIso: string, toIso: string): Promise<HousePoint[] | null> {
  try {
    const rows = await sql()`
      SELECT period_end, home_wh, complete
      FROM house_energy
      WHERE period_end > ${fromIso}::timestamptz
        AND period_end <= ${toIso}::timestamptz
        AND complete
      ORDER BY period_end
    `;
    return housePointsFromRows(rows as Array<Record<string, unknown>>);
  } catch (error) {
    if (isMissingHouseTable(error)) return null;
    throw error;
  }
}

async function loadHouseDays(fromIso: string, toIso: string): Promise<HouseDayPoint[] | null> {
  const bounds = detroitDayBounds(fromIso, toIso);
  try {
    const rows = await sql()`
      SELECT day, home_wh, from_solar_wh, has_half_hour
      FROM house_energy_day
      WHERE day >= ${bounds.fromDay}::date
        AND day <= ${bounds.toDay}::date
      ORDER BY day
    `;
    return (rows as Array<Record<string, unknown>>).map(mapHouseDay);
  } catch (error) {
    if (isMissingHouseTable(error)) return null;
    throw error;
  }
}

/** Drops an incomplete bucket even if the SQL filter was not applied. */
export function housePointsFromRows(rows: Array<Record<string, unknown>>): HousePoint[] {
  return rows.filter((row) => row.complete !== false && row.complete !== "f").map(mapHousePoint);
}

function mapHousePoint(row: Record<string, unknown>): HousePoint {
  return {
    t: new Date(String(row.period_end)).toISOString(),
    homeKw: homeKwFromWh(Number(row.home_wh)),
  };
}

function mapHouseDay(row: Record<string, unknown>): HouseDayPoint {
  return {
    day: isoDate(row.day),
    homeKwh: kwhFromWh(Number(row.home_wh)),
    fromSolarKwh: kwhFromWh(Number(row.from_solar_wh)),
    hasHalfHour: row.has_half_hour === true || row.has_half_hour === "t" || row.has_half_hour === "true",
  };
}

export type EcobeeRow = {
  t: string;
  indoorF: number;
  coolF: number | null;
  heatF: number | null;
  heatPumpSec?: number | null;
  auxHeatSec?: number | null;
  coolSec?: number | null;
  fanSec?: number | null;
  outdoorF?: number | null;
  systemSetting?: string | null;
  /** home, away, or sleep (db/008). Null when the export had no Calendar Event or Program Mode. */
  phase?: string | null;
};

/**
 * Missing table means this database has not run db/004_ecobee.sql yet.
 * History still returns; the indoor layer is empty until the import.
 */
export async function loadEcobee(fromIso: string, toIso: string): Promise<EcobeeRow[]> {
  try {
    const rows = await sql()`
      SELECT sampled_at, indoor_f, cool_set_f, heat_set_f, system_setting, phase,
             heat_pump_sec, aux_heat_sec, cool_sec, fan_sec, outdoor_f
      FROM ecobee_samples
      WHERE sampled_at >= ${fromIso}::timestamptz
        AND sampled_at < ${toIso}::timestamptz
      ORDER BY sampled_at
    `;
    return (rows as Array<Record<string, unknown>>).map(mapEcobee);
  } catch (error) {
    if (isMissingPhase(error)) return loadEcobeeWithoutPhase(fromIso, toIso);
    if (isMissingEcobeeTable(error)) return [];
    throw error;
  }
}

/** Same rows for a database that has not run db/008_ecobee_phase.sql. Every sample then reads as home. */
async function loadEcobeeWithoutPhase(fromIso: string, toIso: string): Promise<EcobeeRow[]> {
  try {
    const rows = await sql()`
      SELECT sampled_at, indoor_f, cool_set_f, heat_set_f, system_setting,
             heat_pump_sec, aux_heat_sec, cool_sec, fan_sec, outdoor_f
      FROM ecobee_samples
      WHERE sampled_at >= ${fromIso}::timestamptz
        AND sampled_at < ${toIso}::timestamptz
      ORDER BY sampled_at
    `;
    return (rows as Array<Record<string, unknown>>).map(mapEcobee);
  } catch (error) {
    if (isMissingEcobeeTable(error)) return [];
    if (isMissingSystemSetting(error)) return loadEcobeeWithoutSetting(fromIso, toIso);
    if (!isMissingEcobeeRuntime(error)) throw error;
    try {
      const rows = await sql()`
        SELECT sampled_at, indoor_f, cool_set_f, heat_set_f, system_setting
        FROM ecobee_samples
        WHERE sampled_at >= ${fromIso}::timestamptz
          AND sampled_at < ${toIso}::timestamptz
        ORDER BY sampled_at
      `;
      return (rows as Array<Record<string, unknown>>).map(mapEcobee);
    } catch (inner) {
      if (!isMissingSystemSetting(inner)) throw inner;
      const rows = await sql()`
        SELECT sampled_at, indoor_f, cool_set_f, heat_set_f
        FROM ecobee_samples
        WHERE sampled_at >= ${fromIso}::timestamptz
          AND sampled_at < ${toIso}::timestamptz
        ORDER BY sampled_at
      `;
      return (rows as Array<Record<string, unknown>>).map(mapEcobee);
    }
  }
}

async function loadEcobeeWithoutSetting(fromIso: string, toIso: string): Promise<EcobeeRow[]> {
  try {
    const rows = await sql()`
      SELECT sampled_at, indoor_f, cool_set_f, heat_set_f,
             heat_pump_sec, aux_heat_sec, cool_sec, fan_sec, outdoor_f
      FROM ecobee_samples
      WHERE sampled_at >= ${fromIso}::timestamptz
        AND sampled_at < ${toIso}::timestamptz
      ORDER BY sampled_at
    `;
    return (rows as Array<Record<string, unknown>>).map(mapEcobee);
  } catch (error) {
    if (isMissingEcobeeTable(error)) return [];
    if (!isMissingEcobeeRuntime(error)) throw error;
    const rows = await sql()`
      SELECT sampled_at, indoor_f, cool_set_f, heat_set_f
      FROM ecobee_samples
      WHERE sampled_at >= ${fromIso}::timestamptz
        AND sampled_at < ${toIso}::timestamptz
      ORDER BY sampled_at
    `;
    return (rows as Array<Record<string, unknown>>).map(mapEcobee);
  }
}

/**
 * Ecobee averaged in SQL so Neon sends one row per bucket. Indoor, setpoints,
 * and outdoor are bucket means (0.1 °F). Runtime seconds are bucket sums.
 * `t` is the bucket start. Buckets line up with UTC (and Detroit) hours.
 */
export async function loadEcobeeBuckets(
  fromIso: string,
  toIso: string,
  minutes: number
): Promise<EcobeeRow[]> {
  const width = `${Math.round(minutes)} minutes`;
  try {
    const rows = await sql()`
      SELECT date_bin(${width}::interval, sampled_at, TIMESTAMPTZ '2000-01-01 00:00:00+00') AS sampled_at,
             round(avg(indoor_f)::numeric, 1) AS indoor_f,
             round(avg(cool_set_f)::numeric, 1) AS cool_set_f,
             round(avg(heat_set_f)::numeric, 1) AS heat_set_f,
             mode() WITHIN GROUP (ORDER BY system_setting) AS system_setting,
             mode() WITHIN GROUP (ORDER BY phase) AS phase,
             sum(heat_pump_sec) AS heat_pump_sec,
             sum(aux_heat_sec) AS aux_heat_sec,
             sum(cool_sec) AS cool_sec,
             sum(fan_sec) AS fan_sec,
             round(avg(outdoor_f)::numeric, 1) AS outdoor_f
      FROM ecobee_samples
      WHERE sampled_at >= ${fromIso}::timestamptz
        AND sampled_at < ${toIso}::timestamptz
      GROUP BY 1
      ORDER BY 1
    `;
    return (rows as Array<Record<string, unknown>>).map(mapEcobee);
  } catch (error) {
    if (isMissingPhase(error)) return loadEcobeeBucketsWithoutPhase(fromIso, toIso, minutes);
    if (isMissingEcobeeTable(error)) return [];
    throw error;
  }
}

/** Same buckets for a database that has not run db/008_ecobee_phase.sql. */
async function loadEcobeeBucketsWithoutPhase(
  fromIso: string,
  toIso: string,
  minutes: number
): Promise<EcobeeRow[]> {
  const width = `${Math.round(minutes)} minutes`;
  try {
    const rows = await sql()`
      SELECT date_bin(${width}::interval, sampled_at, TIMESTAMPTZ '2000-01-01 00:00:00+00') AS sampled_at,
             round(avg(indoor_f)::numeric, 1) AS indoor_f,
             round(avg(cool_set_f)::numeric, 1) AS cool_set_f,
             round(avg(heat_set_f)::numeric, 1) AS heat_set_f,
             mode() WITHIN GROUP (ORDER BY system_setting) AS system_setting,
             sum(heat_pump_sec) AS heat_pump_sec,
             sum(aux_heat_sec) AS aux_heat_sec,
             sum(cool_sec) AS cool_sec,
             sum(fan_sec) AS fan_sec,
             round(avg(outdoor_f)::numeric, 1) AS outdoor_f
      FROM ecobee_samples
      WHERE sampled_at >= ${fromIso}::timestamptz
        AND sampled_at < ${toIso}::timestamptz
      GROUP BY 1
      ORDER BY 1
    `;
    return (rows as Array<Record<string, unknown>>).map(mapEcobee);
  } catch (error) {
    if (isMissingEcobeeTable(error)) return [];
    if (isMissingSystemSetting(error)) return loadEcobeeBucketsWithoutSetting(fromIso, toIso, minutes);
    if (isMissingEcobeeRuntime(error)) return loadEcobee(fromIso, toIso);
    throw error;
  }
}

async function loadEcobeeBucketsWithoutSetting(
  fromIso: string,
  toIso: string,
  minutes: number
): Promise<EcobeeRow[]> {
  const width = `${Math.round(minutes)} minutes`;
  try {
    const rows = await sql()`
      SELECT date_bin(${width}::interval, sampled_at, TIMESTAMPTZ '2000-01-01 00:00:00+00') AS sampled_at,
             round(avg(indoor_f)::numeric, 1) AS indoor_f,
             round(avg(cool_set_f)::numeric, 1) AS cool_set_f,
             round(avg(heat_set_f)::numeric, 1) AS heat_set_f,
             sum(heat_pump_sec) AS heat_pump_sec,
             sum(aux_heat_sec) AS aux_heat_sec,
             sum(cool_sec) AS cool_sec,
             sum(fan_sec) AS fan_sec,
             round(avg(outdoor_f)::numeric, 1) AS outdoor_f
      FROM ecobee_samples
      WHERE sampled_at >= ${fromIso}::timestamptz
        AND sampled_at < ${toIso}::timestamptz
      GROUP BY 1
      ORDER BY 1
    `;
    return (rows as Array<Record<string, unknown>>).map(mapEcobee);
  } catch (error) {
    if (isMissingEcobeeTable(error)) return [];
    if (isMissingEcobeeRuntime(error)) return loadEcobee(fromIso, toIso);
    throw error;
  }
}

function mapEcobee(row: Record<string, unknown>): EcobeeRow {
  return {
    t: new Date(String(row.sampled_at)).toISOString(),
    indoorF: Number(row.indoor_f),
    coolF: num(row.cool_set_f),
    heatF: num(row.heat_set_f),
    heatPumpSec: intOrNull(row.heat_pump_sec),
    auxHeatSec: intOrNull(row.aux_heat_sec),
    coolSec: intOrNull(row.cool_sec),
    fanSec: intOrNull(row.fan_sec),
    outdoorF: num(row.outdoor_f),
    systemSetting: textOrNull(row.system_setting),
    phase: textOrNull(row.phase),
  };
}

function intOrNull(value: unknown): number | null {
  if (value == null || value === "") return null;
  const parsed = Number(value);
  return Number.isFinite(parsed) ? Math.round(parsed) : null;
}

export function isMissingEcobeeRuntime(error: unknown): boolean {
  if (!error || typeof error !== "object") return false;
  if (isMissingSystemSetting(error)) return false;
  const code = "code" in error ? String((error as { code?: unknown }).code) : "";
  if (code === "42703") return true;
  const message = error instanceof Error ? error.message : String(error);
  return /heat_pump_sec|aux_heat_sec|cool_sec|fan_sec|outdoor_f/i.test(message) && /does not exist/i.test(message);
}

export function isMissingSystemSetting(error: unknown): boolean {
  if (!error || typeof error !== "object") return false;
  const message = error instanceof Error ? error.message : String(error);
  return /system_setting/i.test(message) && /does not exist/i.test(message);
}

export function isMissingPhase(error: unknown): boolean {
  if (!error || typeof error !== "object") return false;
  const message = error instanceof Error ? error.message : String(error);
  return /\bphase\b/i.test(message) && /does not exist/i.test(message);
}

export function isMissingEcobeeTable(error: unknown): boolean {
  if (!error || typeof error !== "object") return false;
  const code = "code" in error ? String((error as { code?: unknown }).code) : "";
  if (code === "42P01") return true;
  const message = error instanceof Error ? error.message : String(error);
  return /ecobee_samples/i.test(message) && /does not exist/i.test(message);
}

function mapPoint(row: Record<string, unknown>): HistoryPoint {
  return {
    periodEnd: new Date(String(row.period_end)).toISOString(),
    actualKw: num(row.actual_kw),
    forecastKw: num(row.forecast_kw),
    periodHours: num(row.period_hours),
    tempF: num(row.temp_f),
    precipPct: num(row.precip_pct),
    rateBand: row.rate_band == null ? null : String(row.rate_band),
    importCents: num(row.import_cents),
    outflowCents: num(row.outflow_cents),
  };
}

function asJson<T>(value: unknown): T | null {
  if (value == null) return null;
  if (typeof value === "string") return JSON.parse(value) as T;
  return value as T;
}

function num(value: unknown): number | null {
  if (value == null) return null;
  const n = Number(value);
  return Number.isFinite(n) ? n : null;
}

export type MeterAuth = {
  refreshToken: string | null;
  accessToken: string | null;
  accessExpiresAt: string | null;
  systemId: string | null;
  meterKind: string | null;
  meterFetchedAt: string | null;
};

/** Enphase tokens and the last measured-production pull. Not part of /cache or /history. */
export async function loadMeterAuth(): Promise<MeterAuth> {
  const rows = await sql()`
    SELECT enphase_refresh_token, enphase_access_token, enphase_access_expires_at,
           enphase_system_id, meter_kind, meter_fetched_at
    FROM fetch_state
    WHERE id = 1
  `;
  const row = rows[0] as Record<string, unknown> | undefined;
  if (!row) {
    return {
      refreshToken: null,
      accessToken: null,
      accessExpiresAt: null,
      systemId: null,
      meterKind: null,
      meterFetchedAt: null,
    };
  }
  return {
    refreshToken: textOrNull(row.enphase_refresh_token),
    accessToken: textOrNull(row.enphase_access_token),
    accessExpiresAt: row.enphase_access_expires_at
      ? new Date(String(row.enphase_access_expires_at)).toISOString()
      : null,
    systemId: textOrNull(row.enphase_system_id),
    meterKind: textOrNull(row.meter_kind),
    meterFetchedAt: row.meter_fetched_at ? new Date(String(row.meter_fetched_at)).toISOString() : null,
  };
}

export async function saveMeterAuth(resourceId: string, auth: MeterAuth): Promise<void> {
  const updated = await sql()`
    UPDATE fetch_state SET
      enphase_refresh_token = ${auth.refreshToken},
      enphase_access_token = ${auth.accessToken},
      enphase_access_expires_at = ${auth.accessExpiresAt},
      enphase_system_id = ${auth.systemId},
      meter_kind = ${auth.meterKind},
      meter_fetched_at = ${auth.meterFetchedAt}
    WHERE id = 1
    RETURNING id
  `;
  if (updated.length > 0) return;
  await sql()`
    INSERT INTO fetch_state (
      id, resource_id, enphase_refresh_token, enphase_access_token,
      enphase_access_expires_at, enphase_system_id, meter_kind, meter_fetched_at
    ) VALUES (
      1, ${resourceId}, ${auth.refreshToken}, ${auth.accessToken},
      ${auth.accessExpiresAt}, ${auth.systemId}, ${auth.meterKind}, ${auth.meterFetchedAt}
    )
  `;
}

function textOrNull(value: unknown): string | null {
  if (value == null || value === "") return null;
  return String(value);
}
