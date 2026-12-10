import { describe, expect, it } from "vitest";
import { isMissingEcobeeRuntime, isMissingEcobeeTable, isMissingPhase, isMissingSystemSetting, isoDate } from "./store";

describe("isoDate", () => {
  it("keeps a date-only string", () => {
    expect(isoDate("2026-10-01")).toBe("2026-10-01");
  });

  it("formats a Date from a Postgres date column", () => {
    expect(isoDate(new Date("2026-10-01T00:00:00.000Z"))).toBe("2026-10-01");
  });

  it("reads an ISO instant as its UTC day", () => {
    expect(isoDate("2026-10-01T00:00:00.000Z")).toBe("2026-10-01");
  });
});

describe("ecobee table", () => {
  it("treats a missing ecobee_samples relation as an empty layer", () => {
    expect(isMissingEcobeeTable({ code: "42P01" })).toBe(true);
    expect(isMissingEcobeeTable(new Error('relation "ecobee_samples" does not exist'))).toBe(true);
    expect(isMissingEcobeeTable(new Error("connection reset"))).toBe(false);
  });

  it("treats a database without the runtime columns as the older ecobee shape", () => {
    expect(isMissingEcobeeRuntime({ code: "42703" })).toBe(true);
    expect(isMissingEcobeeRuntime(new Error('column "heat_pump_sec" does not exist'))).toBe(true);
    expect(isMissingEcobeeRuntime(new Error("connection reset"))).toBe(false);
  });

  it("does not treat a missing system_setting column as a missing runtime column", () => {
    const error = new Error('column "system_setting" does not exist');
    expect(isMissingSystemSetting(error)).toBe(true);
    expect(isMissingEcobeeRuntime(error)).toBe(false);
  });
});

describe("missing phase column", () => {
  it("matches only a missing phase column", () => {
    expect(isMissingPhase(new Error('column "phase" does not exist'))).toBe(true);
    expect(isMissingPhase(new Error('column "system_setting" does not exist'))).toBe(false);
    expect(isMissingPhase(new Error("connection reset"))).toBe(false);
  });
});
