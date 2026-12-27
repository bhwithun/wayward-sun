import { describe, expect, it } from "vitest";
import {
  ECOBEE_GAP_MS,
  classifyEcobee,
  ecobeeFill,
  ecobeeFillPieces,
  ecobeeLinePieces,
  prepareEcobee,
  type EcobeeSample,
} from "./ecobee";

const t0 = Date.parse("2026-01-15T05:00:00Z");
const STEP = 5 * 60 * 1000;

type Runtime = Partial<Pick<EcobeeSample, "heatPumpSec" | "auxHeatSec" | "coolSec" | "fanSec">>;

function at(index: number, indoorF: number, setting: string | null, runtime: Runtime = {}, heatF = 68, coolF = 76): EcobeeSample {
  return { t: t0 + index * STEP, indoorF, coolF, heatF, systemSetting: setting, ...runtime };
}

const marks = (samples: EcobeeSample[]) => samples.map(classifyEcobee);

describe("house temp line and HVAC fill", () => {
  it("heat mode with indoor above the setpoint (fireplace) is the cooling band, hollow", () => {
    const mark = classifyEcobee(at(0, 73.5, "heat", { heatPumpSec: 0, auxHeatSec: 0, coolSec: 0 }));
    expect(mark.band).toBe("cooling");
    expect(mark.setF).toBe(68);
    expect(ecobeeFill(mark)).toBe("none");
    const run = marks([at(0, 72, "heat"), at(1, 73.5, "heat"), at(2, 74, "heat")]);
    expect(ecobeeLinePieces(run).map((piece) => piece.band)).toEqual(["cooling"]);
    expect(ecobeeFillPieces(run)).toEqual([]);
  });

  it("cool mode with indoor below the setpoint is the heating band, hollow", () => {
    const mark = classifyEcobee(at(0, 72, "cool", { coolSec: 0 }, 68, 76));
    expect(mark.band).toBe("heating");
    expect(mark.setF).toBe(76);
    expect(ecobeeFill(mark)).toBe("none");
    const run = marks([at(0, 72, "cool"), at(1, 71.5, "cool"), at(2, 72, "cool")]);
    expect(ecobeeLinePieces(run).map((piece) => piece.band)).toEqual(["heating"]);
    expect(ecobeeFillPieces(run)).toEqual([]);
  });

  it("active heating below the setpoint is the heating band with amber fill", () => {
    for (const runtime of [{ heatPumpSec: 120 }, { auxHeatSec: 300 }]) {
      const mark = classifyEcobee(at(0, 66.5, "heat", runtime));
      expect(mark.band).toBe("heating");
      expect(ecobeeFill(mark)).toBe("heating");
    }
    const run = marks([0, 1, 2].map((i) => at(i, 66.5, "heat", { heatPumpSec: 200 })));
    const fills = ecobeeFillPieces(run);
    expect(fills).toHaveLength(1);
    expect(fills[0].fill).toBe("heating");
    expect(fills[0].points).toHaveLength(3);
  });

  it("active cooling above the setpoint is the cooling band with blue fill", () => {
    const mark = classifyEcobee(at(0, 78, "cool", { coolSec: 240 }));
    expect(mark.band).toBe("cooling");
    expect(ecobeeFill(mark)).toBe("cooling");
    const run = marks([0, 1, 2].map((i) => at(i, 78, "cool", { coolSec: 240 })));
    const fills = ecobeeFillPieces(run);
    expect(fills).toHaveLength(1);
    expect(fills[0].fill).toBe("cooling");
  });

  it("fan-only, opposite-side HVAC, and null runtime stay hollow", () => {
    // Fan only while below the setpoint.
    expect(ecobeeFill(classifyEcobee(at(0, 66, "heat", { fanSec: 300, heatPumpSec: 0, auxHeatSec: 0 })))).toBe("none");
    // Heat running while indoor is above the setpoint (fireplace evening).
    expect(ecobeeFill(classifyEcobee(at(0, 72, "heat", { heatPumpSec: 300 })))).toBe("none");
    // Cooling running while indoor is below the cool setpoint.
    expect(ecobeeFill(classifyEcobee(at(0, 72, "cool", { coolSec: 300 })))).toBe("none");
    // Older rows with no runtime columns.
    expect(ecobeeFill(classifyEcobee(at(0, 66, "heat")))).toBe("none");
    expect(ecobeeFill(classifyEcobee(at(0, 78, "cool", { coolSec: null, heatPumpSec: null })))).toBe("none");
    const idle = marks([0, 1, 2].map((i) => at(i, 66, "heat", { fanSec: 300 })));
    expect(ecobeeFillPieces(idle)).toEqual([]);
    expect(ecobeeLinePieces(idle).map((piece) => piece.band)).toEqual(["heating"]);
  });

  it("splits the line and the fill at the setpoint crossing", () => {
    // Heat mode: heating below 68, then fireplace pushes indoor above 68.
    const run = marks([
      at(0, 66, "heat", { heatPumpSec: 300 }),
      at(1, 67, "heat", { heatPumpSec: 300 }),
      at(2, 70, "heat"),
      at(3, 72, "heat"),
    ]);
    const lines = ecobeeLinePieces(run);
    expect(lines.map((piece) => piece.band)).toEqual(["heating", "cooling"]);
    const belowEnd = lines[0].points[lines[0].points.length - 1];
    const aboveStart = lines[1].points[0];
    expect(belowEnd).toBe(aboveStart);
    expect(belowEnd.indoorF).toBeCloseTo(68, 9);
    expect(belowEnd.setF).toBeCloseTo(68, 9);
    // 67 -> 70 crosses 68 one third of the way from sample 1 to sample 2.
    expect(belowEnd.t).toBeCloseTo(t0 + STEP + STEP / 3, 6);
    const fills = ecobeeFillPieces(run);
    expect(fills).toHaveLength(1);
    expect(fills[0].fill).toBe("heating");
    const fillEnd = fills[0].points[fills[0].points.length - 1];
    expect(fillEnd.t).toBeCloseTo(belowEnd.t, 6);
    expect(fillEnd.indoorF).toBeCloseTo(68, 9);
  });

  it("splits fills where heating starts or stops", () => {
    const run = marks([
      at(0, 66, "heat", { heatPumpSec: 0 }),
      at(1, 66, "heat", { heatPumpSec: 0 }),
      at(2, 66.2, "heat", { heatPumpSec: 300 }),
      at(3, 66.8, "heat", { auxHeatSec: 300 }),
      at(4, 67.2, "heat", { heatPumpSec: 0 }),
      at(5, 67.4, "heat", { fanSec: 300 }),
    ]);
    const fills = ecobeeFillPieces(run);
    expect(fills).toHaveLength(1);
    expect(fills[0].fill).toBe("heating");
    expect(fills[0].points.map((point) => point.t)).toEqual([t0 + 2 * STEP, t0 + 3 * STEP]);
    // The whole stretch is still drawn as one continuous line.
    expect(ecobeeLinePieces(run).map((piece) => piece.band)).toEqual(["heating"]);
  });

  it("splits fills where cooling starts or stops", () => {
    const run = marks([
      at(0, 78, "cool", { coolSec: 300 }),
      at(1, 78.5, "cool", { coolSec: 0 }),
      at(2, 79, "cool", { coolSec: 120 }),
      at(3, 78.2, "cool", { coolSec: 120 }),
    ]);
    const fills = ecobeeFillPieces(run);
    expect(fills.map((piece) => piece.points.map((point) => point.t))).toEqual([
      [t0 + 2 * STEP, t0 + 3 * STEP],
    ]);
  });

  it("auto mode: below heat is the heating band, above cool is the cooling band, between is on target", () => {
    expect(classifyEcobee(at(0, 66, "auto")).band).toBe("heating");
    expect(classifyEcobee(at(0, 78, "auto")).band).toBe("cooling");
    expect(classifyEcobee(at(0, 72, "auto")).band).toBe("deadband");
    const run = marks([at(0, 66, "auto", { heatPumpSec: 300 }), at(1, 72, "auto"), at(2, 78, "auto", { coolSec: 300 })]);
    expect(ecobeeLinePieces(run).map((piece) => piece.band)).toEqual(["heating", "deadband", "cooling"]);
    // Cooling starts at the crossing of the cool setpoint, not at the idle sample before it.
    const fills = ecobeeFillPieces(run);
    expect(fills.map((piece) => piece.fill)).toEqual(["cooling"]);
    expect(fills[0].points[0].indoorF).toBeCloseTo(76, 9);
    expect(fills[0].points[0].t).toBeGreaterThan(t0 + STEP);
  });

  it("breaks the line only at gaps longer than 15 minutes", () => {
    const samples = [
      at(0, 72, "heat"),
      { ...at(0, 73, "heat"), t: t0 + ECOBEE_GAP_MS },
      { ...at(0, 74, "heat"), t: t0 + ECOBEE_GAP_MS + 16 * 60 * 1000 },
    ];
    const runs = prepareEcobee(samples, t0, t0 + 3_600_000, 600);
    expect(runs.map((run) => run.length)).toEqual([2, 1]);
  });

  it("keeps a single-sample deviation", () => {
    const samples = [at(0, 68, "heat"), at(1, 68, "heat"), at(2, 73, "heat"), at(3, 68, "heat"), at(4, 68, "heat")];
    const run = prepareEcobee(samples, t0, t0 + 3_600_000, 600)[0];
    const lines = ecobeeLinePieces(run);
    expect(lines.some((piece) => piece.band === "cooling" && piece.points.some((point) => point.indoorF === 73))).toBe(true);
    // Crossings on both sides of the spike split it cleanly.
    expect(lines.map((piece) => piece.band)).toEqual(["deadband", "cooling", "deadband"]);
    const spike = lines[1].points;
    expect(spike[0].indoorF).toBeCloseTo(68, 9);
    expect(spike[spike.length - 1].indoorF).toBeCloseTo(68, 9);
  });

  it("keeps a lone sample run as a drawable point", () => {
    const lines = ecobeeLinePieces(marks([at(0, 72, "heat")]));
    expect(lines).toHaveLength(1);
    expect(lines[0].points).toHaveLength(1);
    expect(lines[0].band).toBe("cooling");
  });

  it("downsamples a pixel column to the sample furthest from the setpoint", () => {
    // Heat mode, one pixel: a small dip below 68 and a larger fireplace excursion above it.
    const samples = [
      at(0, 67.5, "heat", { heatPumpSec: 300 }),
      { ...at(0, 73, "heat"), t: t0 + 60_000 },
      { ...at(0, 68, "heat"), t: t0 + 120_000 },
    ];
    const run = prepareEcobee(samples, t0, t0 + 3_600_000, 1)[0];
    expect(run).toHaveLength(1);
    expect(run[0].indoorF).toBe(73);
    expect(run[0].band).toBe("cooling");
  });

  it("downsampling keeps the kept sample's own runtime", () => {
    const samples = [
      { ...at(0, 66, "heat", { heatPumpSec: 0 }), t: t0 + 1000 },
      { ...at(0, 64, "heat", { heatPumpSec: 300 }), t: t0 + 2000 },
    ];
    const run = prepareEcobee(samples, t0, t0 + 3_600_000, 1)[0];
    expect(run[0].indoorF).toBe(64);
    expect(ecobeeFill(run[0])).toBe("heating");
  });
});
