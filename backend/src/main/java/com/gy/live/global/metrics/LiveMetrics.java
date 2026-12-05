package com.gy.live.global.metrics;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import org.springframework.stereotype.Component;

/**
 * 운영 지표. /actuator/prometheus(METRICS_TOKEN Bearer 필요)로 내보낸다.
 * <ul>
 *   <li>{@code live.broadcasts.live}: 방송 중(LIVE)인 방송 수</li>
 *   <li>{@code live.viewers}: 방송 중인 방들의 시청자(viewer-) 수 합계</li>
 *   <li>{@code donation.confirm.failures{reason}}: 후원 승인 실패. rejected(토스 거절) · unknown(결과 모름) · mismatch(응답이 주문과 다름)</li>
 * </ul>
 * 두 게이지는 LIVE 정리 주기(app.livekit.reconcile-interval, 기본 1분)에 갱신한다. 지표를 긁을 때마다 DB · LiveKit을
 * 부르지 않으려는 것이다(Neon DB가 수집 요청 때문에 잠들지 못하는 일을 피함). 그래서 최대 1분 늦다.
 */
@Component
public class LiveMetrics {

	public static final String REJECTED = "rejected";
	public static final String UNKNOWN = "unknown";
	public static final String MISMATCH = "mismatch";

	private final AtomicLong liveBroadcasts = new AtomicLong();
	private final AtomicLong viewers = new AtomicLong();
	private final Map<String, Counter> donationFailures;

	public LiveMetrics(MeterRegistry registry) {
		Gauge.builder("live.broadcasts.live", liveBroadcasts, AtomicLong::get)
				.description("방송 중(LIVE)인 방송 수").register(registry);
		Gauge.builder("live.viewers", viewers, AtomicLong::get)
				.description("방송 중인 방들의 시청자 수 합계(방송자 제외)").register(registry);
		// 실패가 한 번도 없어도 0으로 보이게 미리 등록한다
		donationFailures = Map.of(
				REJECTED, failureCounter(registry, REJECTED),
				UNKNOWN, failureCounter(registry, UNKNOWN),
				MISMATCH, failureCounter(registry, MISMATCH));
	}

	/** 스프링 밖에서 만든 서비스(단위 테스트)용. 어디에도 내보내지 않는다. */
	public static LiveMetrics noop() {
		return new LiveMetrics(new SimpleMeterRegistry());
	}

	private static Counter failureCounter(MeterRegistry registry, String reason) {
		return Counter.builder("donation.confirm.failures").tag("reason", reason)
				.description("후원 승인 실패 수").register(registry);
	}

	public void recordLive(long liveBroadcastCount, long viewerCount) {
		liveBroadcasts.set(liveBroadcastCount);
		viewers.set(viewerCount);
	}

	public void donationConfirmFailed(String reason) {
		Counter counter = donationFailures.get(reason);
		if (counter != null) {
			counter.increment();
		}
	}
}
