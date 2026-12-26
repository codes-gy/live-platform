package com.gy.live.comment;

/**
 * 시청자에게 보내는 SSE 이벤트 하나. 서버 사이에도 이 모양으로 오간다.
 *
 * @param data JSON 문자열
 */
record StreamEvent(String name, Long broadcastId, String data) {

	static final String ENDED = "ended";
}
