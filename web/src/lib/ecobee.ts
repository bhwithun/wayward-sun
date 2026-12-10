export type EcobeeSample = {
  t: number;
  indoorF: number;
  coolF: number | null;
  heatF: number | null;
  heatPumpSec?: number | null;
  auxHeatSec?: number | null;
  coolSec?: number | null;
  fanSec?: number | null;
  outdoorF?: number | null;
  /** Thermostat System Setting: heat, cool, auto, or off. Not System Mode. */
  systemSetting?: string | null;
  /** Thermostat phase from Calendar Event and Program Mode (db/008). Null or missing counts as home. */
  phase?: string | null;
};

export type EcobeePhase = "home" | "away" | "sleep";

export const PHASES: readonly EcobeePhase[] = ["home", "away", "sleep"];

export const PHASE_LABEL: Record<EcobeePhase, string> = { home: "Home", away: "Away", sleep: "Sleep" };

/** Setpoint text and line colors. Dark theme only; all clear 4.5:1 on #0B1220. */
export const PHASE_COLOR: Record<EcobeePhase, string> = {
  home: "#E8A33D",
  away: "#7A8FA6",
  sleep: "#9B8FE0",
};

/** Normalize a stored phase. Anything unknown, and a missing value, is home. */
export function parsePhase(raw: string | null | undefined): EcobeePhase {
  const text = raw?.trim().toLowerCase();
  return text === "away" || text === "sleep" ? text : "home";
}

export type SystemSetting = "heat" | "cool" | "auto";

/** Normalize a stored or CSV System Setting. Unknown and off are null. */
export function parseSystemSetting(raw: string | null | undefined): SystemSetting | null {
  if (raw == null) return null;
  const text = raw.trim().toLowerCase();
  if (text === "heat" || text === "cool" || text === "auto") return text;
  return null;
}

export const GAS_AUX_DOLLARS_PER_HOUR = 0.6;

/** Aux wins a slot that also ran the heat pump. */
export type HvacSource = "heatPump" | "aux" | "cool";

export type HvacRun = {
  start: number;
  end: number;
  source: HvacSource;
};

export type HvacPresence = {
  heatPump: boolean;
  aux: boolean;
  cool: boolean;
};

export type HvacSummary = {
  heatPumpHours: number;
  auxHours: number;
  coolHours: number;
  fanHours: number;
  gasCostDollars: number;
};

export type EcobeeBand = "deadband" | "cooling" | "heating";

export type EcobeeMark = {
  t: number;
  indoorF: number;
  setF: number | null;
  band: EcobeeBand;
  phase: EcobeePhase;
};

/** A hole longer than this breaks the line and the fill. */
export const ECOBEE_GAP_MS = 15 * 60 * 1000;

const TEMP_MIN = -20;
const TEMP_MAX = 100;

export function classifyEcobee(sample: EcobeeSample): EcobeeMark {
  const cool = finite(sample.coolF);
  const heat = finite(sample.heatF);
  const setting = parseSystemSetting(sample.systemSetting);
  const phase = parsePhase(sample.phase);
  if (setting === "heat") {
    const band: EcobeeBand = heat != null && sample.indoorF < heat ? "heating" : "deadband";
    return { t: sample.t, indoorF: sample.indoorF, setF: heat, band, phase };
  }
  if (setting === "cool") {
    const band: EcobeeBand = cool != null && sample.indoorF > cool ? "cooling" : "deadband";
    return { t: sample.t, indoorF: sample.indoorF, setF: cool, band, phase };
  }
  if (cool != null && sample.indoorF > cool) {
    return { t: sample.t, indoorF: sample.indoorF, setF: cool, band: "cooling", phase };
  }
  if (heat != null && sample.indoorF < heat) {
    return { t: sample.t, indoorF: sample.indoorF, setF: heat, band: "heating", phase };
  }
  return { t: sample.t, indoorF: sample.indoorF, setF: closerSetpoint(sample.indoorF, cool, heat), band: "deadband", phase };
}

function closerSetpoint(indoor: number, cool: number | null, heat: number | null): number | null {
  if (cool == null) return heat;
  if (heat == null) return cool;
  return Math.abs(indoor - cool) <= Math.abs(indoor - heat) ? cool : heat;
}

/** Blank and "off" are not a temperature. */
export function parseEcobeeSetpoint(raw: string | null | undefined): number | null {
  if (raw == null) return null;
  const text = raw.trim().toLowerCase();
  if (text === "" || text === "off" || text === "null" || text === "nan") return null;
  const value = Number(text);
  return Number.isFinite(value) ? value : null;
}

export function hvacSummary(samples: EcobeeSample[], from: number, to: number, now?: number): HvacSummary {
  let heat = 0;
  let aux = 0;
  let cool = 0;
  let fan = 0;
  for (const sample of samples) {
    if (sample.t < from || sample.t >= to) continue;
    if (now != null && sample.t > now) continue;
    heat += sample.heatPumpSec ?? 0;
    aux += sample.auxHeatSec ?? 0;
    cool += sample.coolSec ?? 0;
    fan += sample.fanSec ?? 0;
  }
  const auxHours = aux / 3600;
  return {
    heatPumpHours: heat / 3600,
    auxHours,
    coolHours: cool / 3600,
    fanHours: fan / 3600,
    gasCostDollars: auxHours * GAS_AUX_DOLLARS_PER_HOUR,
  };
}

export function hvacSummaryLabel(summary: HvacSummary, dollarsPerHour = GAS_AUX_DOLLARS_PER_HOUR): string {
  const hours = (value: number) => `${value.toFixed(1)} h`;
  const parts: string[] = [];
  if (summary.heatPumpHours >= 0.05) parts.push(`Heat pump ${hours(summary.heatPumpHours)}`);
  if (summary.auxHours >= 0.05) parts.push(`Aux heat ${hours(summary.auxHours)}`);
  if (summary.coolHours >= 0.05) parts.push(`Cool ${hours(summary.coolHours)}`);
  if (summary.auxHours >= 0.05) parts.push(`Gas ≈ $${(summary.auxHours * dollarsPerHour).toFixed(2)}`);
  return parts.join(" · ");
}

export function hvacPresence(samples: EcobeeSample[], from: number, to: number, now?: number): HvacPresence {
  let heatPump = false;
  let aux = false;
  let cool = false;
  for (const sample of samples) {
    if (sample.t < from || sample.t >= to) continue;
    if (now != null && sample.t > now) continue;
    if ((sample.heatPumpSec ?? 0) > 0) heatPump = true;
    if ((sample.auxHeatSec ?? 0) > 0) aux = true;
    if ((sample.coolSec ?? 0) > 0) cool = true;
  }
  return { heatPump, aux, cool };
}

/** Aux covers a slot that also ran the heat pump. */
export function hvacSource(sample: EcobeeSample): HvacSource | null {
  if ((sample.auxHeatSec ?? 0) > 0) return "aux";
  if ((sample.coolSec ?? 0) > 0) return "cool";
  if ((sample.heatPumpSec ?? 0) > 0) return "heatPump";
  return null;
}

/** Contiguous samples of one source. Idle slots and holes longer than 15 minutes break the segment. */
export function hvacRuns(samples: EcobeeSample[], from: number, to: number, now?: number): HvacRun[] {
  const window = samples
    .filter((sample) => sample.t >= from && sample.t < to && (now == null || sample.t <= now))
    .sort((a, b) => a.t - b.t);
  const runs: HvacRun[] = [];
  let start: number | null = null;
  let end = 0;
  let source: HvacSource | null = null;
  const flush = () => {
    if (start != null && source != null && end > start) runs.push({ start, end, source });
    start = null;
    source = null;
  };
  window.forEach((sample, index) => {
    const next = window[index + 1];
    const previous = window[index - 1];
    const slotSec = next ? Math.min(20 * 60, Math.max(60, (next.t - sample.t) / 1000)) : 300;
    const nextSource = hvacSource(sample);
    const gap = previous != null && sample.t - previous.t > 15 * 60 * 1000;
    if (gap || nextSource == null || nextSource !== source) flush();
    if (nextSource == null) return;
    if (start == null) {
      start = sample.t;
      source = nextSource;
    }
    end = sample.t + slotSec * 1000;
  });
  flush();
  return runs;
}

/** A flat piece of the setpoint: one phase at one setpoint value, from `start` up to `end`. */
export type SetpointSegment = {
  phase: EcobeePhase;
  setF: number;
  start: number;
  /** Exclusive: the time of the first sample after this segment, or the end of the last sample's slot. */
  end: number;
};

/** Setpoint values closer than this are the same level. */
const SETPOINT_SAME_F = 0.05;
/** Two samples farther apart than this are separated by a hole in the data. */
const SLOT_MAX_MS = 20 * 60 * 1000;
const SLOT_DEFAULT_MS = 5 * 60 * 1000;

/**
 * One run of marks (no data holes) as flat setpoint segments for drawing.
 * A segment is one phase at one setpoint value. It ends, leaving a gap, where
 * the phase changes, where the setpoint value changes, or where the setpoint
 * is missing. A single-sample segment still gets its slot, so it is drawn.
 */
export function setpointSegments(run: EcobeeMark[]): SetpointSegment[] {
  const out: SetpointSegment[] = [];
  let current: SetpointSegment | null = null;
  run.forEach((mark, index) => {
    const next = run[index + 1];
    const previous = run[index - 1];
    const step = next
      ? next.t - mark.t
      : previous
        ? mark.t - previous.t
        : SLOT_DEFAULT_MS;
    const slotEnd = mark.t + Math.min(SLOT_MAX_MS, Math.max(60 * 1000, step));
    if (mark.setF == null) {
      current = null;
      return;
    }
    const sameLevel = current != null && Math.abs(current.setF - mark.setF) < SETPOINT_SAME_F;
    if (current != null && current.phase === mark.phase && sameLevel) {
      current.end = slotEnd;
      return;
    }
    current = { phase: mark.phase, setF: mark.setF, start: mark.t, end: slotEnd };
    out.push(current);
  });
  return out;
}

/**
 * The sample the pointer is over, for the hover/tap readout: the latest sample
 * at or before t whose slot reaches t. A slot runs from its sample to the next
 * one, or 5 minutes for the last sample. Gaps between drawn segments are not
 * holes in the data, so the readout still works there. Inside a hole (more than
 * 15 minutes to the next sample) the nearest sample within maxGapMs is used,
 * and null when there is none.
 */
export function ecobeeSampleAt(samples: EcobeeSample[], t: number, maxGapMs = ECOBEE_GAP_MS): EcobeeSample | null {
  let lo = 0;
  let hi = samples.length;
  while (lo < hi) {
    const mid = (lo + hi) >> 1;
    if (samples[mid].t <= t) lo = mid + 1;
    else hi = mid;
  }
  const before = samples[lo - 1];
  if (before != null) {
    const next = samples[lo];
    const slotEnd = next != null && next.t - before.t <= ECOBEE_GAP_MS ? next.t : before.t + SLOT_DEFAULT_MS;
    if (t < slotEnd) return before;
  }
  return nearestEcobeeSample(samples, t, maxGapMs);
}

/** Phases that have a setpoint to draw in [from, to], in Home, Away, Sleep order. For the legend. */
export function phasesPresent(samples: EcobeeSample[], from: number, to: number, now?: number): EcobeePhase[] {
  const seen = new Set<EcobeePhase>();
  for (const sample of samples) {
    if (sample.t < from || sample.t >= to || (now != null && sample.t > now)) continue;
    if (classifyEcobee(sample).setF == null) continue;
    seen.add(parsePhase(sample.phase));
  }
  return PHASES.filter((phase) => seen.has(phase));
}

/** The sample nearest to t, or null when none is within maxGapMs. Samples must be sorted by t. */
export function nearestEcobeeSample(samples: EcobeeSample[], t: number, maxGapMs = ECOBEE_GAP_MS): EcobeeSample | null {
  let lo = 0;
  let hi = samples.length - 1;
  while (lo < hi) {
    const mid = (lo + hi) >> 1;
    if (samples[mid].t < t) lo = mid + 1;
    else hi = mid;
  }
  let best: EcobeeSample | null = null;
  for (const candidate of [samples[lo - 1], samples[lo]]) {
    if (candidate == null) continue;
    if (best == null || Math.abs(candidate.t - t) < Math.abs(best.t - t)) best = candidate;
  }
  return best != null && Math.abs(best.t - t) <= maxGapMs ? best : null;
}

export function ecobeeFillSegments(run: EcobeeMark[]): EcobeeMark[][] {
  const segments: EcobeeMark[][] = [];
  let index = 0;
  while (index < run.length) {
    const band = run[index].band;
    let end = index + 1;
    while (end < run.length && run[end].band === band) end += 1;
    if (band !== "deadband" && end - index >= 2) segments.push(run.slice(index, end));
    index = end;
  }
  return segments;
}

/**
 * Keep samples in [from, to), split raw gaps, then one mark per pixel column.
 * Gaps are split before bucketing so downsampling cannot draw across a hole.
 */
export function prepareEcobee(
  samples: EcobeeSample[],
  from: number,
  to: number,
  plotWidthPx: number,
  gapMs = ECOBEE_GAP_MS,
  now?: number
): EcobeeMark[][] {
  const end = now != null && now < to ? now : to;
  if (plotWidthPx < 1 || end <= from) return [];
  const window = samples
    .filter(
      (sample) =>
        Number.isFinite(sample.indoorF) &&
        sample.t >= from &&
        sample.t < to &&
        (now == null || sample.t <= now)
    )
    .sort((a, b) => a.t - b.t);
  if (window.length === 0) return [];
  const span = end - from;
  const runs: EcobeeSample[][] = [];
  let current: EcobeeSample[] = [];
  for (const sample of window) {
    const previous = current[current.length - 1];
    if (previous && sample.t - previous.t > gapMs) {
      runs.push(current);
      current = [];
    }
    current.push(sample);
  }
  if (current.length > 0) runs.push(current);
  return runs.map((run) => downsampleEcobee(run, from, span, plotWidthPx));
}

export function downsampleEcobee(
  run: EcobeeSample[],
  from: number,
  spanMs: number,
  plotWidthPx: number
): EcobeeMark[] {
  if (run.length === 0 || plotWidthPx < 1 || spanMs <= 0) return [];
  const buckets = new Map<number, EcobeeMark>();
  for (const sample of run) {
    const mark = classifyEcobee(sample);
    const px = Math.min(plotWidthPx - 1, Math.max(0, Math.floor(((mark.t - from) / spanMs) * plotWidthPx)));
    const existing = buckets.get(px);
    if (!existing || gapScore(mark) >= gapScore(existing)) buckets.set(px, mark);
  }
  return [...buckets.entries()].sort((a, b) => a[0] - b[0]).map((entry) => entry[1]);
}

export function sharedFahrenheitRange(
  outdoorF: number[],
  indoor: EcobeeSample[],
  from: number,
  to: number,
  scaleToData: boolean,
  pad = true
): { min: number; max: number } {
  if (!scaleToData) return { min: TEMP_MIN, max: TEMP_MAX };
  const values: number[] = [];
  for (const temp of outdoorF) if (Number.isFinite(temp)) values.push(temp);
  for (const sample of indoor) {
    if (!Number.isFinite(sample.indoorF) || sample.t < from || sample.t >= to) continue;
    values.push(sample.indoorF);
    if (sample.coolF != null && Number.isFinite(sample.coolF)) values.push(sample.coolF);
    if (sample.heatF != null && Number.isFinite(sample.heatF)) values.push(sample.heatF);
  }
  if (values.length === 0) return { min: TEMP_MIN, max: TEMP_MAX };
  let lo = Math.min(...values);
  let hi = Math.max(...values);
  if (hi - lo < 6) {
    const mid = (lo + hi) / 2;
    lo = mid - 3;
    hi = mid + 3;
  }
  if (!pad) return { min: lo, max: hi };
  const margin = Math.max((hi - lo) * 0.08, 0.5);
  return { min: lo - margin, max: hi + margin };
}

export type TemperatureGrid = {
  min: number;
  max: number;
  step: number;
  ticks: number[];
};

/** °F grid on a round step. Fitted ends use the tightest readable snap. Ticks within 3° of 32 are omitted. */
export function temperatureGrid(dataMin: number, dataMax: number, snapEnds: boolean): TemperatureGrid {
  let lo = dataMin;
  let hi = dataMax;
  if (hi - lo < 1) {
    lo -= 5;
    hi += 5;
  }
  let step = chooseTempStep(hi - lo);
  if (snapEnds) {
    const fit = tightestTempFit(lo, hi);
    lo = fit.min;
    hi = fit.max;
    step = fit.step;
  }
  const ticks: number[] = [];
  const add = (value: number) => {
    if (value < lo - 1e-6 || value > hi + 1e-6) return;
    if (Math.abs(value - 32) <= 3) return;
    if (ticks.some((tick) => Math.abs(tick - value) < 0.01)) return;
    ticks.push(value);
  };
  add(lo);
  add(hi);
  for (let tick = Math.ceil(lo / step - 1e-9) * step; tick <= hi + 1e-6; tick += step) add(tick);
  ticks.sort((a, b) => a - b);
  return { min: lo, max: hi, step, ticks };
}

export function tightestTempFit(dataMin: number, dataMax: number): { step: number; min: number; max: number } {
  const steps = [5, 10, 20, 25, 50, 100];
  const fits = steps.map((step) => {
    const min = Math.floor(dataMin / step) * step;
    let max = Math.ceil(dataMax / step) * step;
    if (max <= min) max = min + step;
    return { step, min, max };
  });
  const readable = fits.filter((fit) => {
    const intervals = (fit.max - fit.min) / fit.step;
    return intervals >= 2 && intervals <= 6;
  });
  const pool = readable.length > 0 ? readable : fits;
  const fit = pool.reduce((best, next) => {
    const span = next.max - next.min;
    const bestSpan = best.max - best.min;
    if (span < bestSpan - 1e-6) return next;
    if (Math.abs(span - bestSpan) <= 1e-6 && next.step > best.step) return next;
    return best;
  });
  return fit;
}

export function chooseTempStep(span: number): number {
  const options = [5, 10, 20, 50, 100];
  return options.reduce((best, step) => (stepScore(span, step) < stepScore(span, best) ? step : best));
}

function stepScore(span: number, step: number): number {
  const intervals = span / step;
  if (intervals < 2) return 10 + (2 - intervals);
  if (intervals > 6) return 10 + (intervals - 6);
  return Math.abs(intervals - 3);
}

function gapScore(mark: EcobeeMark): number {
  if (mark.band === "cooling") return mark.indoorF - (mark.setF ?? mark.indoorF);
  if (mark.band === "heating") return (mark.setF ?? mark.indoorF) - mark.indoorF;
  return 0;
}

function finite(value: number | null): number | null {
  return value != null && Number.isFinite(value) ? value : null;
}
