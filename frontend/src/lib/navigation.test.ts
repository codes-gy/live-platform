import { describe, expect, it } from "vitest";
import { loginPath, safeNext } from "./navigation";

describe("safeNext", () => {
  it("사이트 안 경로는 그대로", () => {
    expect(safeNext("/broadcasts/3?tab=chat")).toBe("/broadcasts/3?tab=chat");
  });

  it.each(["//evil.com", "/\\evil.com", "https://evil.com", "evil", ""])("외부로 나가는 값 %j는 기본 경로로", (next) => {
    expect(safeNext(next)).toBe("/");
  });

  it("값이 없거나 여러 개면 첫 값 기준", () => {
    expect(safeNext(undefined, "/me")).toBe("/me");
    expect(safeNext(["/a", "/b"])).toBe("/a");
    expect(safeNext(["//evil.com", "/b"])).toBe("/");
  });
});

describe("loginPath", () => {
  it("돌아갈 주소를 인코딩해 붙인다", () => {
    expect(loginPath("/broadcasts/3?tab=chat")).toBe("/login?next=%2Fbroadcasts%2F3%3Ftab%3Dchat");
  });
});
