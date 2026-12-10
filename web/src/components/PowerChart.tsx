"use client";

import { useEffect, useRef, useState, type PointerEvent as ReactPointerEvent } from "react";
import { rateSteps, type RateSample, type RateVertex } from "@/lib/dte";
import {
  PHASE_COLOR,
  PHASE_LABEL,
  classifyEcobee,
  ecobeeFillSegments,
  hvacRuns,
  type HvacRun,
  ecobeeSampleAt,
  parsePhase,
  prepareEcobee,
  setpointSegments,
  sharedFahrenheitRange,
  temperatureGrid,
  type EcobeeSample,
} from "@/lib/ecobee";
import {
  HOUSE_HOUR_MS,
  HOUSE_SCALE_MAX_KW,
  houseClippedSamples,
  houseDetailIsHalfHour,
  housePlotSamples,
  houseStepRuns,
  type HouseSample,
} from "@/lib/house";
import { columnKwh, FORECAST_GAP_MS, forecastStrokes, hasColumnKwh, isNight, type SeriesPoint, type SunSpan } from "@/lib/series";
import { detroitParts } from "@/lib/time";

const LIVE = "#2EE6A6";
const FORECAST = "#F5C542";
const NOW = "rgba(255, 255, 255, 0.60)";
const GRID = "rgba(74, 98, 136, 0.45)";
const INK = "#E8EEF7";
const PRECIP = "rgba(77, 208, 200, 0.40)";
const BUY = { r: 229, g: 127, b: 216 };
const SELL = { r: 123, g: 216, b: 143 };
const TEMP = "#E6E1F0";
const TOO_WARM = "#4DA3FF";
const TOO_COOL = "#FF9800";
const HEAT_PUMP = "#00897B";
const AUX_HEAT = "#EF5350";
const COOL_RUN = "#90CAF9";
const HOUSE = "#B39DDB";

const SOLAR_MAX = 8;
const PRECIP_MAX = 100;
const RATE_MIN = 0;
const RATE_MAX = 40;

export type ChartLayers = {
  solcast: boolean;
  enphase: boolean;
  temp: boolean;
  precip: boolean;
  buy: boolean;
  sell: boolean;
  ecobee: boolean;
  hvac: boolean;
  house: boolean;
};

export type WeatherMark = { t: number; tempF: number; precipPct: number | null };

type Props = {
  points: SeriesPoint[];
  weather: WeatherMark[];
  from: number;
  to: number;
  now: number;
  layers: ChartLayers;
  sun: SunSpan[];
  rates: RateSample[];
  demo: boolean;
  ecobee?: EcobeeSample[];
  house?: HouseSample[];
};

/** Where the chart drew things, so a pointer position can be turned back into a time and a temperature. */
type Geometry = {
  left: number;
  right: number;
  yTemp: (temp: number) => number;
  /** Ecobee samples up to now, sorted by time. */
  ecobee: EcobeeSample[];
};

type Readout = {
  /** Pixel position inside the chart box. */
  x: number;
  y: number;
  width: number;
  time: string;
  setpoint: number | null;
  indoor: number;
  phase: string;
  color: string;
};

const READOUT_TIME = new Intl.DateTimeFormat("en-US", {
  timeZone: "America/Detroit",
  weekday: "short",
  hour: "numeric",
  minute: "2-digit",
});

export function PowerChart(props: Props) {
  const ref = useRef<HTMLCanvasElement>(null);
  const geometry = useRef<Geometry | null>(null);
  const [readout, setReadout] = useState<Readout | null>(null);

  useEffect(() => {
    const canvas = ref.current;
    if (!canvas) return;
    const draw = () => {
      geometry.current = paint(canvas, props);
    };
    draw();
    const observer = new ResizeObserver(draw);
    observer.observe(canvas);
    return () => observer.disconnect();
  }, [props]);

  // A tap outside the chart closes the readout that a touch left open.
  useEffect(() => {
    if (!readout) return;
    const close = (event: PointerEvent) => {
      if (event.target !== ref.current) setReadout(null);
    };
    document.addEventListener("pointerdown", close);
    return () => document.removeEventListener("pointerdown", close);
  }, [readout]);

  // Mouse hover, touch tap or drag: name the phase of the setpoint under the pointer.
  const showReadout = (event: ReactPointerEvent<HTMLCanvasElement>) => {
    const canvas = ref.current;
    const geo = geometry.current;
    if (!canvas || !geo || !props.layers.ecobee || geo.right <= geo.left) return setReadout(null);
    const box = canvas.getBoundingClientRect();
    const x = event.clientX - box.left;
    const t = props.from + ((x - geo.left) / (geo.right - geo.left)) * (props.to - props.from);
    const sample = ecobeeSampleAt(geo.ecobee, t);
    if (!sample) return setReadout(null);
    const pxOf = (time: number) => geo.left + ((time - props.from) / (props.to - props.from)) * (geo.right - geo.left);
    const sampleX = pxOf(sample.t);
    // Only when the pointer is on the data (within 20 px of the sample), not over a hole.
    if (Math.abs(sampleX - x) > 20) return setReadout(null);
    const mark = classifyEcobee(sample);
    const phase = parsePhase(sample.phase);
    setReadout({
      x: sampleX,
      y: geo.yTemp(mark.setF ?? sample.indoorF),
      width: box.width,
      time: READOUT_TIME.format(new Date(sample.t)),
      setpoint: mark.setF,
      indoor: sample.indoorF,
      phase: PHASE_LABEL[phase],
      color: PHASE_COLOR[phase],
    });
  };

  return (
    <div className="chart-box">
      <canvas
        ref={ref}
        className="chart"
        aria-label="Solcast, Enphase, weather, rates, and indoor temperature chart"
        onPointerMove={showReadout}
        onPointerDown={showReadout}
        onPointerLeave={(event) => {
          if (event.pointerType === "mouse") setReadout(null);
        }}
      />
      {readout && (
        <div
          className={`chart-readout${readout.x > readout.width / 2 ? " left" : ""}`}
          style={{ left: readout.x, top: Math.max(4, readout.y - 8) }}
          role="status"
        >
          <i className="chart-readout-dot" style={{ background: readout.color }} />
          <span className="chart-readout-time">{readout.time}</span>
          <span>
            {readout.setpoint != null ? (
              <>
                Setpoint <b style={{ color: readout.color }}>{formatDegrees(readout.setpoint)}</b>
              </>
            ) : (
              "No setpoint"
            )}
          </span>
          <span style={{ color: readout.color }}>{readout.phase}</span>
          <span className="chart-readout-indoor">Indoor {formatDegrees(readout.indoor)}</span>
        </div>
      )}
    </div>
  );
}

function formatDegrees(value: number): string {
  return `${Math.round(value * 10) / 10}°F`;
}

function paint(canvas: HTMLCanvasElement, props: Props): Geometry | null {
  const parent = canvas.parentElement;
  canvas.style.width = "100%";
  canvas.style.maxWidth = "100%";
  const width = Math.max(1, parent?.clientWidth ?? 640);
  const plotHeight = 320;
  const height = plotHeight;
  const dpr = window.devicePixelRatio || 1;
  canvas.width = Math.round(width * dpr);
  canvas.height = Math.round(height * dpr);
  canvas.style.height = `${height}px`;
  const ctx = canvas.getContext("2d");
  if (!ctx) return null;
  ctx.setTransform(dpr, 0, 0, dpr, 0, 0);
  ctx.clearRect(0, 0, width, height);

  const units = axisUnits(props.layers);
  const showTempLabels = props.layers.temp || props.layers.ecobee;
  const left = showTempLabels || units !== "none" ? 52 : 12;
  const right = width - 18;
  const showPower = props.layers.solcast || props.layers.enphase;
  const showSolarScale = showPower || props.layers.house;
  const ecobee = (props.ecobee ?? []).filter((sample) => sample.t <= props.now);
  const showDegrees = props.layers.temp || props.layers.ecobee;
  const oneDay = props.to - props.from > 0 && props.to - props.from <= 26 * 60 * 60 * 1000;
  const weekColumns = !oneDay && props.to - props.from <= 10 * 24 * 60 * 60 * 1000;
  const oneDayKwh = oneDay && (props.layers.solcast || props.layers.enphase) && hasColumnKwh(props.points, props.from, props.to, props.now);
  const top = (showDegrees ? 28 : 16) + (weekColumns ? 20 : 0);
  const bottom = plotHeight - ((oneDay || showSolarScale || weekColumns ? 36 : 28) + (oneDayKwh ? 18 : 0));
  const plotW = Math.max(1, right - left);
  const plotH = Math.max(1, bottom - top);
  const span = Math.max(1, props.to - props.from);

  const xOf = (t: number) => left + ((t - props.from) / span) * plotW;
  const ySolar = (kw: number) => bottom - (clamp(kw / SOLAR_MAX, 0, 1) * plotH);
  const outdoor = props.layers.temp
    ? props.weather.filter((mark) => mark.t >= props.from && mark.t < props.to).map((mark) => mark.tempF)
    : [];
  const rawTemps = sharedFahrenheitRange(
    outdoor,
    props.layers.ecobee ? ecobee : [],
    props.from,
    props.to,
    props.layers.ecobee,
    !props.layers.ecobee
  );
  const tempGrid = temperatureGrid(rawTemps.min, rawTemps.max, props.layers.ecobee);
  const tempRange = { min: tempGrid.min, max: tempGrid.max };
  const tempSpan = Math.max(0.001, tempRange.max - tempRange.min);
  const yTemp = (temp: number) => bottom - (clamp((temp - tempRange.min) / tempSpan, 0, 1) * plotH);
  const yPop = (pop: number) => bottom - (clamp(pop / PRECIP_MAX, 0, 1) * plotH);
  const yRate = (cents: number) =>
    bottom - (clamp((cents - RATE_MIN) / (RATE_MAX - RATE_MIN), 0, 1) * plotH);

  if (props.layers.buy || props.layers.sell) {
    const steps = rateSteps(new Date(props.from), new Date(props.to), props.rates);
    const baseline = yRate(RATE_MIN);
    const ceiling = yRate(RATE_MAX);
    const rateFill = props.layers.house ? 0.1 : 0.2;
    const rateEdge = props.layers.house ? 0.35 : 0.55;
    if (props.layers.buy) fillSteps(ctx, steps.buy, xOf, yRate, baseline, ceiling, BUY, rateFill, rateEdge);
    if (props.layers.sell) fillSteps(ctx, steps.sell, xOf, yRate, baseline, ceiling, SELL, rateFill, rateEdge);
  }

  if (props.layers.precip && props.weather.length >= 2) {
    const bar = (plotW / props.weather.length) * 0.65;
    ctx.fillStyle = PRECIP;
    for (const mark of props.weather) {
      if (mark.precipPct == null || mark.precipPct <= 0) continue;
      const x = xOf(mark.t);
      if (x < left || x > right) continue;
      const y = yPop(mark.precipPct);
      ctx.fillRect(x - bar / 2, y, bar, bottom - y);
    }
  }

  ctx.strokeStyle = GRID;
  ctx.lineWidth = 1;
  ctx.fillStyle = INK;
  ctx.font = "12px ui-sans-serif, system-ui, sans-serif";
  if (showTempLabels) {
    for (const tick of tempGrid.ticks) {
      const y = yTemp(tick);
      ctx.beginPath();
      ctx.moveTo(left, y);
      ctx.lineTo(right, y);
      ctx.stroke();
      const labelY = Math.abs(tick - tempRange.max) < 0.01 ? top + 12 : Math.abs(tick - tempRange.min) < 0.01 ? bottom : y + 4;
      ctx.fillText(`${Math.round(tick)}°F`, 4, labelY);
    }
  } else {
    for (const step of [0, 1, 2]) {
      const y = ySolar((SOLAR_MAX * step) / 2);
      ctx.beginPath();
      ctx.moveTo(left, y);
      ctx.lineTo(right, y);
      ctx.stroke();
    }
  }
  if (units === "solar") {
    ctx.fillText("8 kW", 6, top + 12);
    ctx.fillText("4 kW", 6, ySolar(4) + 4);
    ctx.fillText("0 kW", 6, bottom);
  } else if (units === "temp") {
    // Labeled with the round grid above.
  } else if (units === "precip") {
    ctx.fillText("100%", 6, top + 12);
    ctx.fillText("50%", 6, yPop(50) + 4);
    ctx.fillText("0%", 6, bottom);
  } else if (units === "rates") {
    for (let cents = 0; cents <= RATE_MAX; cents += 10) {
      const y = cents === RATE_MAX ? top + 12 : cents === RATE_MIN ? bottom : yRate(cents);
      ctx.fillText(`${cents}¢`, 6, y);
    }
  }

  if (showDegrees) drawFreezeReference(ctx, yTemp, left, right, tempRange.min, tempRange.max);

  const ecobeeEnd = Math.min(props.to, props.now);
  if (props.layers.ecobee) drawEcobee(ctx, ecobee, props.from, ecobeeEnd, plotW, xOf, yTemp, "fill", props.now);

  if (props.layers.solcast) {
    const gold = forecastStrokes(props.points, props.now);
    strokeSeries(ctx, gold.past, xOf, ySolar, FORECAST, props.demo, 0.5, FORECAST_GAP_MS);
    strokeSeries(ctx, gold.future, xOf, ySolar, FORECAST, props.demo, 1, FORECAST_GAP_MS);
  }
  if (props.layers.enphase) {
    strokeSeries(ctx, props.points.filter((p) => p.kind === "live"), xOf, ySolar, LIVE, props.demo, 1);
  }
  if (props.layers.house) {
    const plotted = housePlotSamples(props.house ?? [], props.from, props.to);
    const bucket = houseDetailIsHalfHour(props.from, props.to) ? 30 * 60 * 1000 : HOUSE_HOUR_MS;
    strokeHouse(ctx, plotted, bucket, xOf, ySolar, ySolar(HOUSE_SCALE_MAX_KW));
  }

  if (props.layers.temp && props.weather.length >= 2) {
    strokeTemp(ctx, props.weather, xOf, yTemp, props.sun);
  }
  if (props.layers.ecobee) drawEcobee(ctx, ecobee, props.from, ecobeeEnd, plotW, xOf, yTemp, "line", props.now, dpr);

  const laneH = props.layers.hvac ? 10 : 0;
  const laneGap = props.layers.hvac ? 4 : 0;
  const laneTop = top - laneGap - laneH;
  if (props.layers.hvac) {
    const trackRight = props.now < props.from ? left : props.now >= props.to ? right : xOf(props.now);
    drawRuntimeLane(
      ctx,
      hvacRuns(ecobee, props.from, Math.min(props.to, props.now), props.now),
      xOf,
      left,
      trackRight,
      right,
      laneTop,
      laneH
    );
  }

  if (oneDay) {
    drawHourAxis(ctx, props.from, props.to, xOf, left, right, top, bottom, oneDayKwh ? bottom + 14 : height - 8);
    if (oneDayKwh) {
      drawDayColumns(ctx, props.from, props.to, xOf, left, right, laneTop, props.points, props.now, height, width, false);
    }
  } else if (weekColumns) {
    drawDayColumns(ctx, props.from, props.to, xOf, left, right, laneTop, props.points, props.now, height, width, true);
  }

  if (props.now >= props.from && props.now < props.to) {
    const nowX = xOf(props.now);
    ctx.strokeStyle = NOW;
    ctx.lineWidth = 2;
    ctx.setLineDash([]);
    ctx.beginPath();
    ctx.moveTo(nowX, props.layers.hvac ? laneTop : top);
    ctx.lineTo(nowX, bottom);
    ctx.stroke();
  }
  return { left, right, yTemp, ecobee: [...ecobee].sort((a, b) => a.t - b.t) };
}

function drawDayColumns(
  ctx: CanvasRenderingContext2D,
  from: number,
  to: number,
  xOf: (t: number) => number,
  left: number,
  right: number,
  laneTop: number,
  points: SeriesPoint[],
  now: number,
  height: number,
  chartWidth: number,
  dayNames: boolean
) {
  ctx.save();
  ctx.fillStyle = INK;
  ctx.font = "12px ui-sans-serif, system-ui, sans-serif";
  ctx.textAlign = "center";
  const labelY = Math.max(14, laneTop - 10);
  const kwhY = height - 8;
  let anyEnergy = false;
  for (let midnight = from; midnight < to; midnight += 24 * 60 * 60 * 1000) {
    const noon = midnight + 12 * 60 * 60 * 1000;
    if (noon < from || noon >= to) continue;
    const x = xOf(noon);
    if (x <= left + 8 || x >= right - 8) continue;
    if (dayNames) {
      ctx.fillStyle = INK;
      const parts = detroitParts(new Date(noon));
      ctx.fillText(`${parts.weekday} ${parts.day}`, x, labelY);
    }
    const next = midnight + 24 * 60 * 60 * 1000;
    const kwh = columnKwh(points, midnight, next, now);
    if (kwh != null) {
      anyEnergy = true;
      ctx.fillStyle = FORECAST;
      ctx.fillText(`${Math.round(kwh)}`, x, kwhY);
    }
  }
  if (anyEnergy && chartWidth >= 400) {
    ctx.fillStyle = FORECAST;
    ctx.textAlign = "left";
    ctx.fillText("kWh", 4, kwhY);
  }
  ctx.restore();
}

function hourClock(hour: number): string {
  if (hour === 0) return "12a";
  if (hour === 12) return "12p";
  if (hour < 12) return `${hour}a`;
  return `${hour - 12}p`;
}

function drawHourAxis(
  ctx: CanvasRenderingContext2D,
  from: number,
  to: number,
  xOf: (t: number) => number,
  left: number,
  right: number,
  top: number,
  bottom: number,
  labelY: number
) {
  ctx.save();
  ctx.strokeStyle = GRID;
  ctx.fillStyle = INK;
  ctx.font = "11px ui-sans-serif, system-ui, sans-serif";
  ctx.textAlign = "center";
  ctx.lineWidth = 1;
  ctx.setLineDash([]);
  for (let t = from; t < to; t += 3 * 60 * 60 * 1000) {
    const hour = detroitParts(new Date(t)).hour;
    if (hour % 3 !== 0) continue;
    const x = xOf(t);
    if (x < left || x > right) continue;
    ctx.beginPath();
    ctx.moveTo(x, top);
    ctx.lineTo(x, bottom);
    ctx.stroke();
    if (x > left + 22 && x < right - 22) ctx.fillText(hourClock(hour), x, labelY);
  }
  ctx.restore();
}

function strokeHouse(
  ctx: CanvasRenderingContext2D,
  samples: HouseSample[],
  bucketMs: number,
  xOf: (t: number) => number,
  yOf: (kw: number) => number,
  capY: number
) {
  const runs = houseStepRuns(samples, bucketMs);
  if (runs.length > 0) {
    ctx.save();
    ctx.strokeStyle = HOUSE;
    ctx.lineWidth = 1.5;
    ctx.lineJoin = "miter";
    ctx.lineCap = "butt";
    ctx.setLineDash([]);
    ctx.beginPath();
    for (const run of runs) {
      run.forEach((vertex, index) => {
        const x = xOf(vertex.t);
        const y = yOf(vertex.kw);
        if (index === 0) ctx.moveTo(x, y);
        else ctx.lineTo(x, y);
      });
    }
    ctx.stroke();
    ctx.restore();
  }
  ctx.save();
  ctx.fillStyle = HOUSE;
  for (const sample of houseClippedSamples(samples)) {
    const x = xOf(sample.t - bucketMs / 2);
    ctx.beginPath();
    ctx.moveTo(x, capY - 7);
    ctx.lineTo(x - 4.5, capY);
    ctx.lineTo(x + 4.5, capY);
    ctx.closePath();
    ctx.fill();
  }
  ctx.restore();
}

function strokeSeries(
  ctx: CanvasRenderingContext2D,
  points: SeriesPoint[],
  xOf: (t: number) => number,
  yOf: (kw: number) => number,
  color: string,
  demo: boolean,
  alpha: number,
  maxGapMs?: number
) {
  if (points.length < 2) return;
  ctx.save();
  ctx.globalAlpha = alpha;
  ctx.strokeStyle = color;
  ctx.lineWidth = 2;
  ctx.lineJoin = "round";
  ctx.lineCap = "round";
  ctx.setLineDash(demo ? [5, 4] : []);
  ctx.beginPath();
  points.forEach((point, index) => {
    const x = xOf(point.t);
    const y = yOf(point.kw);
    const gap = index > 0 && maxGapMs != null && point.t - points[index - 1].t > maxGapMs;
    if (index === 0 || gap) ctx.moveTo(x, y);
    else ctx.lineTo(x, y);
  });
  ctx.stroke();
  ctx.restore();
}

function fillSteps(
  ctx: CanvasRenderingContext2D,
  vertices: RateVertex[],
  xOf: (t: number) => number,
  yOf: (cents: number) => number,
  baseline: number,
  ceiling: number,
  color: { r: number; g: number; b: number },
  fillAlpha = 0.2,
  edgeAlpha = 0.55
) {
  if (vertices.length < 2) return;
  const wash = ctx.createLinearGradient(0, ceiling, 0, baseline);
  wash.addColorStop(0, `rgba(${color.r}, ${color.g}, ${color.b}, ${fillAlpha})`);
  wash.addColorStop(1, `rgba(${color.r}, ${color.g}, ${color.b}, 0)`);
  ctx.save();
  ctx.fillStyle = wash;
  ctx.beginPath();
  ctx.moveTo(xOf(vertices[0].t), baseline);
  vertices.forEach((vertex) => ctx.lineTo(xOf(vertex.t), yOf(vertex.cents)));
  ctx.lineTo(xOf(vertices[vertices.length - 1].t), baseline);
  ctx.closePath();
  ctx.fill();
  ctx.beginPath();
  vertices.forEach((vertex, index) => {
    const x = xOf(vertex.t);
    const y = yOf(vertex.cents);
    if (index === 0) ctx.moveTo(x, y);
    else ctx.lineTo(x, y);
  });
  ctx.strokeStyle = `rgba(${color.r}, ${color.g}, ${color.b}, ${edgeAlpha})`;
  ctx.lineWidth = 1;
  ctx.lineJoin = "miter";
  ctx.lineCap = "butt";
  ctx.setLineDash([]);
  ctx.stroke();
  ctx.restore();
}

function drawFreezeReference(
  ctx: CanvasRenderingContext2D,
  yOf: (temp: number) => number,
  left: number,
  right: number,
  tempMin: number,
  tempMax: number
) {
  if (!(tempMin < 32 && tempMax > 32)) return;
  const y = yOf(32);
  ctx.save();
  ctx.strokeStyle = "rgba(255, 255, 255, 0.25)";
  ctx.lineWidth = 1;
  ctx.setLineDash([2, 4]);
  ctx.beginPath();
  ctx.moveTo(left, y);
  ctx.lineTo(right, y);
  ctx.stroke();
  ctx.setLineDash([]);
  const text = "32°";
  ctx.font = "11px ui-sans-serif, system-ui, sans-serif";
  ctx.textAlign = "left";
  const textWidth = ctx.measureText(text).width;
  const boxLeft = left + 4;
  ctx.fillStyle = "rgba(11, 18, 32, 0.88)";
  ctx.beginPath();
  ctx.roundRect(boxLeft, y - 13, textWidth + 8, 14, 4);
  ctx.fill();
  ctx.fillStyle = "rgba(255, 255, 255, 0.92)";
  ctx.fillText(text, boxLeft + 4, y - 3);
  ctx.restore();
}

function strokeTemp(
  ctx: CanvasRenderingContext2D,
  weather: WeatherMark[],
  xOf: (t: number) => number,
  yOf: (temp: number) => number,
  sun: SunSpan[]
) {
  type Seg = { pts: WeatherMark[]; night: boolean };
  const segments: Seg[] = [];
  for (const mark of weather) {
    const night = isNight(mark.t, sun);
    const last = segments[segments.length - 1];
    if (!last || last.night !== night) {
      const seed = last ? [last.pts[last.pts.length - 1], mark] : [mark];
      segments.push({ pts: seed, night });
    } else {
      last.pts.push(mark);
    }
  }
  for (const segment of segments) {
    if (segment.pts.length < 2) continue;
    ctx.save();
    ctx.lineJoin = "round";
    ctx.lineCap = "round";
    ctx.setLineDash(segment.night ? [9, 7] : []);
    ctx.globalAlpha = segment.night ? 0.3 : 1;
    ctx.strokeStyle = TEMP;
    ctx.lineWidth = 1.6;
    trace(ctx, segment.pts, xOf, yOf);
    ctx.restore();
  }
}

function trace(
  ctx: CanvasRenderingContext2D,
  points: WeatherMark[],
  xOf: (t: number) => number,
  yOf: (temp: number) => number
) {
  ctx.beginPath();
  points.forEach((point, index) => {
    const x = xOf(point.t);
    const y = yOf(point.tempF);
    if (index === 0) ctx.moveTo(x, y);
    else ctx.lineTo(x, y);
  });
  ctx.stroke();
}

function drawEcobee(
  ctx: CanvasRenderingContext2D,
  samples: EcobeeSample[],
  from: number,
  to: number,
  plotW: number,
  xOf: (t: number) => number,
  yOf: (temp: number) => number,
  phase: "fill" | "line",
  now?: number,
  dpr = 1
) {
  const runs = prepareEcobee(samples, from, to, Math.max(1, Math.round(plotW)), undefined, now);
  for (const run of runs) {
    if (phase === "fill") {
      for (const segment of ecobeeFillSegments(run)) {
        ctx.beginPath();
        segment.forEach((mark, index) => {
          const x = xOf(mark.t);
          const y = yOf(mark.indoorF);
          if (index === 0) ctx.moveTo(x, y);
          else ctx.lineTo(x, y);
        });
        for (let index = segment.length - 1; index >= 0; index -= 1) {
          const mark = segment[index];
          ctx.lineTo(xOf(mark.t), yOf(mark.setF ?? mark.indoorF));
        }
        ctx.closePath();
        ctx.fillStyle = segment[0].band === "cooling" ? "rgba(77, 163, 255, 0.40)" : "rgba(255, 152, 0, 0.50)";
        ctx.fill();
      }
      continue;
    }
    ctx.save();
    ctx.setLineDash([]);
    ctx.lineJoin = "round";
    ctx.lineCap = "round";
    ctx.lineWidth = 1;
    for (const segment of ecobeeFillSegments(run)) {
      ctx.beginPath();
      ctx.strokeStyle = segment[0].band === "cooling" ? TOO_WARM : TOO_COOL;
      segment.forEach((mark, index) => {
        const x = xOf(mark.t);
        const y = yOf(mark.indoorF);
        if (index === 0) ctx.moveTo(x, y);
        else ctx.lineTo(x, y);
      });
      ctx.stroke();
    }
    // The setpoint takes the color of its thermostat phase (Home, Away, Sleep).
    // Each phase at one setpoint value is its own flat horizontal segment, with a
    // gap where the phase or the value changes. Segments are never joined.
    ctx.lineWidth = 1.75;
    ctx.lineCap = "butt";
    ctx.lineJoin = "miter";
    const segments = setpointSegments(run);
    segments.forEach((segment, index) => {
      let x1 = xOf(segment.start);
      let x2 = xOf(segment.end);
      const before = segments[index - 1];
      const after = segments[index + 1];
      if (before != null && Math.abs(before.end - segment.start) < 1000) x1 += gapPx(x2 - x1);
      if (after != null && Math.abs(after.start - segment.end) < 1000) x2 -= gapPx(x2 - x1);
      if (x2 - x1 < 1) {
        // A very short segment keeps a visible sliver, centered.
        const mid = (x1 + x2) / 2;
        x1 = mid - 0.75;
        x2 = mid + 0.75;
      }
      const y = yOf(segment.setF);
      ctx.strokeStyle = PHASE_COLOR[segment.phase];
      ctx.beginPath();
      ctx.moveTo(x1, y);
      ctx.lineTo(x2, y);
      ctx.stroke();
    });
    ctx.restore();
  }
}

/** Blank space taken off each side of a boundary between two setpoint segments. */
function gapPx(segmentWidth: number): number {
  return Math.min(3, Math.max(0, segmentWidth * 0.2));
}

function drawRuntimeLane(
  ctx: CanvasRenderingContext2D,
  runs: HvacRun[],
  xOf: (t: number) => number,
  left: number,
  trackRight: number,
  right: number,
  laneTop: number,
  laneHeight: number
) {
  if (laneHeight < 1 || right <= left) return;
  ctx.save();
  const colorFor = (source: HvacRun["source"]) =>
    source === "aux" ? AUX_HEAT : source === "cool" ? COOL_RUN : HEAT_PUMP;
  const trackEnd = Math.min(right, Math.max(left, trackRight));
  if (trackEnd - left >= 1) {
    ctx.fillStyle = "rgba(255, 255, 255, 0.08)";
    ctx.beginPath();
    ctx.roundRect(left, laneTop, trackEnd - left, laneHeight, laneHeight / 2);
    ctx.fill();
  }
  for (const run of runs) {
    const x1 = Math.min(right, Math.max(left, xOf(run.start)));
    const x2 = Math.min(right, Math.max(left, xOf(run.end)));
    const span = x2 - x1;
    if (span < 1) continue;
    ctx.fillStyle = colorFor(run.source);
    ctx.beginPath();
    ctx.roundRect(x1, laneTop, span, laneHeight, Math.min(laneHeight / 2, span / 2));
    ctx.fill();
  }
  ctx.restore();
}

function axisUnits(layers: ChartLayers): "none" | "solar" | "temp" | "precip" | "rates" {
  const labeled: Array<"solar" | "temp" | "precip" | "rates"> = [];
  if (layers.solcast || layers.enphase || layers.house) labeled.push("solar");
  if (layers.temp || layers.ecobee) labeled.push("temp");
  if (layers.precip) labeled.push("precip");
  if (layers.buy || layers.sell) labeled.push("rates");
  return labeled.length === 1 ? labeled[0] : "none";
}

function clamp(value: number, min: number, max: number): number {
  return Math.min(max, Math.max(min, value));
}
