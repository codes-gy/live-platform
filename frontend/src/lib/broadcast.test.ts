import { describe, expect, it } from "vitest";
import { describeTime, formatAgo, formatDuration, type Broadcast } from "./broadcast";

const NOW = Date.parse("2026-12-05T12:00:00Z");
const minutesAgo = (m: number) => new Date(NOW - m * 60_000).toISOString();

describe("formatAgo", () => {
  it.each([
    [0, "방금"],
    [5, "5분 전"],
    [59, "59분 전"],
    [60, "1시간 전"],
    [23 * 60 + 59, "23시간 전"],
  ])("%i분 전 → %s", (minutes, expected) => {
    expect(formatAgo(minutesAgo(minutes), NOW)).toBe(expected);
  });

  it("하루가 넘으면 날짜로 보여 준다", () => {
    expect(formatAgo(minutesAgo(25 * 60), NOW)).toContain("12월");
  });

  it("값이 없으면 빈 문자열", () => {
    expect(formatAgo(null, NOW)).toBe("");
  });
});

describe("formatDuration", () => {
  it("시작~종료 시간을 시간 · 분으로", () => {
    expect(formatDuration("2026-12-05T10:00:00Z", "2026-12-05T11:05:30Z")).toBe("1시간 5분");
  });

  it("종료 전이면 지금까지", () => {
    expect(formatDuration(minutesAgo(42), null, NOW)).toBe("42분");
  });

  it("1분이 안 되거나 시각이 뒤집혀 있으면 1분 미만", () => {
    expect(formatDuration(minutesAgo(0), null, NOW)).toBe("1분 미만");
    expect(formatDuration("2026-12-05T11:00:00Z", "2026-12-05T10:00:00Z")).toBe("1분 미만");
  });

  it("시작하지 않았으면 빈 문자열", () => {
    expect(formatDuration(null, null, NOW)).toBe("");
  });
});

describe("describeTime", () => {
  const base: Broadcast = {
    id: 1,
    title: "방송",
    description: null,
    status: "READY",
    owner: { id: 1, nickname: "방송주인", avatarUpdatedAt: null },
    startedAt: null,
    endedAt: null,
    createdAt: minutesAgo(10),
    updatedAt: minutesAgo(10),
    thumbnailUpdatedAt: null,
  };

  it("상태마다 기준 시각이 다르다", () => {
    expect(describeTime(base, NOW)).toBe("10분 전 등록");
    expect(describeTime({ ...base, status: "LIVE", startedAt: minutesAgo(3) }, NOW)).toBe("3분 전 시작");
    expect(describeTime({ ...base, status: "ENDED", startedAt: minutesAgo(130), endedAt: minutesAgo(5) }, NOW))
      .toBe("5분 전 종료 · 2시간 5분 방송");
  });
});
