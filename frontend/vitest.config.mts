import { defineConfig } from "vitest/config";

/**
 * 순수 로직(리듀서 · 유틸) 단위 테스트. 브라우저 화면 확인은 Playwright E2E(e2e/)가 맡는다.
 * 날짜 표시가 실행 환경 시간대에 따라 달라지지 않게 서비스 기준 시간대(KST)로 고정한다.
 */
export default defineConfig({
  test: {
    include: ["src/**/*.test.ts"],
    environment: "node",
    env: { TZ: "Asia/Seoul" },
  },
});
