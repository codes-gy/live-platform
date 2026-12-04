import { describe, expect, it } from "vitest";
import { formatPlayTime, formatSize } from "./recordings";

describe("formatPlayTime", () => {
  it.each([
    [65_000, "1:05"],
    [3_725_000, "1:02:05"],
    [0, "0:00"],
    [59_600, "1:00"],
  ])("%ims → %s", (ms, expected) => {
    expect(formatPlayTime(ms)).toBe(expected);
  });

  it("길이를 모르면(녹화 중 · 실패) 빈 문자열", () => {
    expect(formatPlayTime(null)).toBe("");
  });
});

describe("formatSize", () => {
  it.each([
    [100, "1KB"],
    [512 * 1024, "512KB"],
    [1024 * 1024, "1.0MB"],
    [1_572_864, "1.5MB"],
  ])("%i바이트 → %s", (bytes, expected) => {
    expect(formatSize(bytes)).toBe(expected);
  });

  it("크기를 모르면 빈 문자열", () => {
    expect(formatSize(null)).toBe("");
  });
});
