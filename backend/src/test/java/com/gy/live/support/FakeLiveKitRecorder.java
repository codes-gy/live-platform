package com.gy.live.support;

import com.gy.live.livekit.LiveKitException;
import com.gy.live.livekit.LiveKitRecorder;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import livekit.LivekitEgress.EgressInfo;

/** LiveKit Egress 대신 녹화 시작 요청을 기록하고, 상태 조회에는 테스트가 정해 둔 녹화 작업 정보를 돌려준다. */
public class FakeLiveKitRecorder implements LiveKitRecorder {

	public record Started(String roomName, String objectKey, String egressId) {
	}

	public final List<Started> started = new CopyOnWriteArrayList<>();
	public volatile boolean enabled = true;
	public volatile boolean failStart;
	/** 상태 조회가 연결 실패하게 한다. */
	public volatile boolean failLookup;
	/** 상태 조회가 응답하기 전에 실행한다(느린 LiveKit 응답 · 여러 서버 동시 실행 흉내). */
	public volatile Runnable beforeLookup = () -> { };
	private final Map<String, EgressInfo> egresses = new ConcurrentHashMap<>();
	private final AtomicInteger lookups = new AtomicInteger();

	public void reset() {
		started.clear();
		enabled = true;
		failStart = false;
		failLookup = false;
		beforeLookup = () -> { };
		egresses.clear();
		lookups.set(0);
	}

	/** LiveKit 쪽 녹화 작업 상태를 정한다. 정하지 않은 egress ID는 LiveKit에 없는 것으로 본다. */
	public void putEgress(EgressInfo info) {
		egresses.put(info.getEgressId(), info);
	}

	public int lookups() {
		return lookups.get();
	}

	@Override
	public boolean enabled() {
		return enabled;
	}

	@Override
	public String startRoomRecording(String roomName, String objectKey) {
		if (failStart) {
			throw new LiveKitException("가짜 녹화 실패");
		}
		String egressId = "EG_" + UUID.randomUUID();
		started.add(new Started(roomName, objectKey, egressId));
		return egressId;
	}

	@Override
	public Optional<EgressInfo> findEgress(String egressId) {
		lookups.incrementAndGet();
		beforeLookup.run();
		if (failLookup) {
			throw new LiveKitException("가짜 녹화 상태 조회 실패");
		}
		return Optional.ofNullable(egresses.get(egressId));
	}
}
