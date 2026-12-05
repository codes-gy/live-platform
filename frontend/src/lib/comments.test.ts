import { describe, expect, it } from "vitest";
import {
  commentsReducer,
  emptyComments,
  formatCommentTime,
  sortedComments,
  type Comment,
  type CommentPage,
  type CommentsState,
} from "./comments";

function comment(id: number, content = `댓글 ${id}`): Comment {
  return {
    id,
    broadcastId: 1,
    author: { id: 7, nickname: "시청자" },
    content,
    createdAt: "2026-12-05T01:00:00Z",
    updatedAt: null,
  };
}

/** 서버 응답처럼 새 것이 앞(id 내림차순) */
function page(ids: number[], hasNext = false): CommentPage {
  return { items: ids.map((id) => comment(id)), hasNext, nextBefore: hasNext ? ids[ids.length - 1] : null };
}

const ids = (state: CommentsState) => sortedComments(state).map((c) => c.id);

describe("commentsReducer", () => {
  it("첫 페이지를 받으면 댓글과 이전 페이지 커서를 채운다", () => {
    const state = commentsReducer(emptyComments, { type: "first-page", page: page([5, 4, 3], true) });

    expect(ids(state)).toEqual([3, 4, 5]);
    expect(state.hasOlder).toBe(true);
    expect(state.nextBefore).toBe(3);
  });

  it("SSE로 온 내 댓글과 POST 응답이 겹쳐도 한 번만 보인다", () => {
    let state = commentsReducer(emptyComments, { type: "first-page", page: page([2, 1]) });
    state = commentsReducer(state, { type: "upsert", comment: comment(3) });
    state = commentsReducer(state, { type: "upsert", comment: comment(3) });

    expect(ids(state)).toEqual([1, 2, 3]);
  });

  it("재연결 첫 페이지는 그 범위 안의 기존 항목을 교체하고 더 새 항목만 남긴다", () => {
    let state = commentsReducer(emptyComments, { type: "first-page", page: page([4, 3, 2]) });
    // 끊긴 사이 SSE로 6이 먼저 왔고, 서버에서는 3이 삭제됐다
    state = commentsReducer(state, { type: "upsert", comment: comment(6) });
    state = commentsReducer(state, { type: "first-page", page: page([5, 4, 2]) });

    expect(ids(state)).toEqual([2, 4, 5, 6]);
  });

  it("빈 첫 페이지면 SSE로 받은 항목은 남긴다", () => {
    let state = commentsReducer(emptyComments, { type: "upsert", comment: comment(1) });
    state = commentsReducer(state, { type: "first-page", page: page([]) });

    expect(ids(state)).toEqual([1]);
    expect(state.hasOlder).toBe(false);
    expect(state.nextBefore).toBeNull();
  });

  it("이전 페이지는 기존 댓글에 합치고 커서를 옮긴다", () => {
    let state = commentsReducer(emptyComments, { type: "first-page", page: page([6, 5], true) });
    state = commentsReducer(state, { type: "older-page", page: page([4, 3]) });

    expect(ids(state)).toEqual([3, 4, 5, 6]);
    expect(state.hasOlder).toBe(false);
    expect(state.nextBefore).toBeNull();
  });

  it("수정 이벤트는 가지고 있는 댓글만 바꾸고, 모르는 댓글이면 상태를 그대로 둔다", () => {
    const state = commentsReducer(emptyComments, { type: "first-page", page: page([2, 1]) });

    const edited = commentsReducer(state, { type: "edited", comment: comment(2, "고친 내용") });
    expect(edited.byId.get(2)?.content).toBe("고친 내용");

    const unknown = commentsReducer(state, { type: "edited", comment: comment(99, "오래된 댓글") });
    expect(unknown).toBe(state);
  });

  it("삭제는 그 댓글만 빼고, 없는 id면 상태를 그대로 둔다", () => {
    const state = commentsReducer(emptyComments, { type: "first-page", page: page([2, 1]) });

    expect(ids(commentsReducer(state, { type: "remove", id: 2 }))).toEqual([1]);
    expect(commentsReducer(state, { type: "remove", id: 99 })).toBe(state);
  });

  it("이전 상태를 바꾸지 않는다(React 상태 비교가 동작하도록)", () => {
    const state = commentsReducer(emptyComments, { type: "first-page", page: page([1]) });
    const before = new Map(state.byId);

    commentsReducer(state, { type: "upsert", comment: comment(2) });
    commentsReducer(state, { type: "remove", id: 1 });

    expect(state.byId).toEqual(before);
    expect(emptyComments.byId.size).toBe(0);
  });
});

describe("formatCommentTime", () => {
  it("방송 시작과 같은 날이면 시각만 보여 준다", () => {
    const text = formatCommentTime("2026-12-05T05:30:00Z", "2026-12-05T01:00:00Z");

    expect(text).toContain("30");
    expect(text).not.toContain("12월");
  });

  it("다른 날(다시보기)이면 날짜도 붙인다", () => {
    const text = formatCommentTime("2026-12-07T05:30:00Z", "2026-12-05T01:00:00Z");

    expect(text).toContain("12월");
    expect(text).toContain("7일");
  });

  it("날짜 경계는 KST 기준이다(UTC로는 같은 날이어도 KST로 다음 날이면 날짜를 붙인다)", () => {
    // 12-05 14:00Z = 12-05 23:00 KST, 12-05 16:00Z = 12-06 01:00 KST
    const text = formatCommentTime("2026-12-05T16:00:00Z", "2026-12-05T14:00:00Z");

    expect(text).toContain("6일");
  });
});
