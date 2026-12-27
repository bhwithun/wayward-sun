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
};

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

/**
 * Where indoor sits relative to the setpoint that applies: "heating" is below it,
 * "cooling" is above it, "deadband" is on target, between the auto setpoints, or
 * has no setpoint to compare. The house-temp line itself is always white; the band
 * only decides which fill (if the HVAC is correcting) can appear.
 */
export type EcobeeBand = "deadband" | "cooling" | "heating";

/** Fill drawn between the house-temp line and the setpoint while the HVAC corrects a deviation. */
export type EcobeeFill = "none" | "heating" | "cooling";

export type EcobeeMark = {
  t: number;
  indoorF: number;
  setF: number | null;
  band: EcobeeBand;
  /** Heat pump or aux heat ran in this sample. Fan-only and missing runtime are false. */
  heatOn: boolean;
  /** Cooling ran in this sample. */
  coolOn: boolean;
};

/** A hole longer than this breaks the line and the fill. */
export const ECOBEE_GAP_MS = 15 * 60 * 1000;

const TEMP_MIN = -20;
const TEMP_MAX = 100;

export function classifyEcobee(sample: EcobeeSample): EcobeeMark {
  const cool = finite(sample.coolF);
  const heat = finite(sample.heatF);
  const setting = parseSystemSetting(sample.systemSetting);
  const heatOn = (sample.heatPumpSec ?? 0) > 0 || (sample.auxHeatSec ?? 0) > 0;
  const coolOn = (sample.coolSec ?? 0) > 0;
  const mark = (setF: number | null, band: EcobeeBand): EcobeeMark => ({
    t: sample.t,
    indoorF: sample.indoorF,
    setF,
    band,
    heatOn,
    coolOn,
  });
  // The band says which side of the setpoint indoor is on. In heat mode indoor
  // above the heat setpoint (a fireplace, say) is "cooling", and in cool mode
  // indoor below the cool setpoint is "heating". The fill
  // depends on the HVAC runtime; see ecobeeFill.
  if (setting === "heat") {
    if (heat == null) return mark(heat, "deadband");
    if (sample.indoorF < heat) return mark(heat, "heating");
    if (sample.indoorF > heat) return mark(heat, "cooling");
    return mark(heat, "deadband");
  }
  if (setting === "cool") {
    if (cool == null) return mark(cool, "deadband");
    if (sample.indoorF > cool) return mark(cool, "cooling");
    if (sample.indoorF < cool) return mark(cool, "heating");
    return mark(cool, "deadband");
  }
  if (cool != null && sample.indoorF > cool) return mark(cool, "cooling");
  if (heat != null && sample.indoorF < heat) return mark(heat, "heating");
  return mark(closerSetpoint(sample.indoorF, cool, heat), "deadband");
}

/**
 * Active heating fills amber, active cooling fills blue. A deviation the HVAC is
 * not correcting (off, fan-only, running on the other side, or unknown runtime)
 * stays hollow.
 */
export function ecobeeFill(mark: Pick<EcobeeMark, "band" | "heatOn" | "coolOn">): EcobeeFill {
  if (mark.band === "heating" && mark.heatOn) return "heating";
  if (mark.band === "cooling" && mark.coolOn) return "cooling";
  return "none";
}

/** A point on the drawn house-temp / setpoint geometry. Crossings sit between samples. */
export type EcobeeVertex = {
  t: number;
  indoorF: number;
  setF: number | null;
  band: EcobeeBand;
  fill: EcobeeFill;
};

/** A stretch of the house-temp line on one side of the setpoint. "deadband" is on target. */
export type EcobeeLinePiece = { band: EcobeeBand; points: EcobeeVertex[] };

/** A filled area between the house-temp line and the setpoint. */
export type EcobeeFillPiece = { fill: Exclude<EcobeeFill, "none">; points: EcobeeVertex[] };

function vertex(mark: EcobeeMark): EcobeeVertex {
  return { t: mark.t, indoorF: mark.indoorF, setF: mark.setF, band: mark.band, fill: ecobeeFill(mark) };
}

/** Indoor is level with the drawn setpoint, so a fill can close onto it here. */
function onSetpoint(v: EcobeeVertex): boolean {
  return v.band === "deadband" && v.setF != null && Math.abs(v.indoorF - v.setF) < 1e-9;
}

/**
 * Marks of one gap-free run, with a vertex inserted wherever the indoor line
 * crosses its setpoint, so colors and fills split exactly at the crossing.
 * The crossing is where the straight indoor segment meets the straight setpoint segment.
 */
export function ecobeeVertices(run: EcobeeMark[]): EcobeeVertex[] {
  if (run.length === 0) return [];
  const out: EcobeeVertex[] = [vertex(run[0])];
  for (let index = 1; index < run.length; index += 1) {
    const a = run[index - 1];
    const b = run[index];
    if (a.setF != null && b.setF != null) {
      const da = a.indoorF - a.setF;
      const db = b.indoorF - b.setF;
      if ((da < 0 && db > 0) || (da > 0 && db < 0)) {
        const f = da / (da - db);
        const level = a.setF + (b.setF - a.setF) * f;
        out.push({ t: a.t + (b.t - a.t) * f, indoorF: level, setF: level, band: "deadband", fill: "none" });
      }
    }
    out.push(vertex(b));
  }
  return out;
}

function edgeBand(a: EcobeeVertex, b: EcobeeVertex): EcobeeBand {
  if (a.band === "cooling" || b.band === "cooling") return "cooling";
  if (a.band === "heating" || b.band === "heating") return "heating";
  return "deadband";
}

/**
 * The house-temp line for one run, split by side of the setpoint. The drawn line is
 * white throughout. Every indoor sample is drawn,
 * including single-sample deviations and on-target stretches. Pieces of different
 * colors share the crossing vertex so the line stays continuous.
 */
export function ecobeeLinePieces(run: EcobeeMark[]): EcobeeLinePiece[] {
  const vertices = ecobeeVertices(run);
  if (vertices.length === 0) return [];
  if (vertices.length === 1) return [{ band: vertices[0].band, points: vertices }];
  const pieces: EcobeeLinePiece[] = [];
  let band = edgeBand(vertices[0], vertices[1]);
  let points: EcobeeVertex[] = [vertices[0], vertices[1]];
  for (let index = 2; index < vertices.length; index += 1) {
    const next = edgeBand(vertices[index - 1], vertices[index]);
    if (next === band) {
      points.push(vertices[index]);
    } else {
      pieces.push({ band, points });
      band = next;
      points = [vertices[index - 1], vertices[index]];
    }
  }
  pieces.push({ band, points });
  return pieces;
}

/**
 * Fill along the edge between two vertices: both ends actively correcting the same
 * way, or one end correcting and the other level with the setpoint (a crossing).
 * An edge into an idle sample is not filled, so a fill never smears across idle time.
 */
function edgeFill(a: EcobeeVertex, b: EcobeeVertex): EcobeeFill {
  if (a.fill !== "none" && a.fill === b.fill) return a.fill;
  if (a.fill !== "none" && onSetpoint(b)) return a.fill;
  if (b.fill !== "none" && onSetpoint(a)) return b.fill;
  return "none";
}

/**
 * Filled areas for one run. Fills split where the indoor line crosses the setpoint
 * and where active heating or cooling starts or stops. A lone active sample has no
 * width and draws no fill; its line still shows the deviation.
 */
export function ecobeeFillPieces(run: EcobeeMark[]): EcobeeFillPiece[] {
  const vertices = ecobeeVertices(run);
  if (vertices.length < 2) return [];
  const pieces: EcobeeFillPiece[] = [];
  let fill: EcobeeFill = "none";
  let points: EcobeeVertex[] = [];
  for (let index = 1; index < vertices.length; index += 1) {
    const edge = edgeFill(vertices[index - 1], vertices[index]);
    if (edge !== "none" && edge === fill) {
      points.push(vertices[index]);
      continue;
    }
    if (fill !== "none") pieces.push({ fill, points });
    fill = edge;
    points = edge !== "none" ? [vertices[index - 1], vertices[index]] : [];
  }
  if (fill !== "none") pieces.push({ fill, points });
  return pieces;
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

/** Distance from the drawn setpoint, so the furthest sample in a pixel column wins. */
function gapScore(mark: EcobeeMark): number {
  return mark.setF == null ? 0 : Math.abs(mark.indoorF - mark.setF);
}

function finite(value: number | null): number | null {
  return value != null && Number.isFinite(value) ? value : null;
}
