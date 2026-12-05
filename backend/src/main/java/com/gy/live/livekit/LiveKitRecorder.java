package com.gy.live.livekit;

import java.util.Optional;
import livekit.LivekitEgress.EgressInfo;

/** LiveKit Egress로 방 전체(화면 · 소리)를 MP4로 녹화해 저장소(R2)에 올린다. 테스트에서는 가짜로 바꾼다. */
public interface LiveKitRecorder {

	/** 녹화 설정(R2 키)이 있는지. 없으면 녹화를 시도하지 않는다. */
	boolean enabled();

	/**
	 * 방 녹화를 시작한다. 방이 닫히면 LiveKit이 녹화를 끝내고 egress_ended 웹훅을 보낸다.
	 *
	 * @param objectKey 버킷 안에 저장할 파일 위치
	 * @return LiveKit egress ID. 실패하면 {@link LiveKitException}
	 */
	String startRoomRecording(String roomName, String objectKey);

	/**
	 * 녹화 작업의 현재 상태를 LiveKit에 조회한다(egress_ended 웹훅을 못 받은 녹화 정리용).
	 *
	 * @return LiveKit에 없으면 empty. 조회 자체가 실패하면 {@link LiveKitException}
	 */
	Optional<EgressInfo> findEgress(String egressId);
}
