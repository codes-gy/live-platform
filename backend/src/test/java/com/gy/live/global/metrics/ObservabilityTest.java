package com.gy.live.global.metrics;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.gy.live.broadcast.BroadcastLiveService;
import com.gy.live.livekit.RoomNames;
import com.gy.live.support.AuthSupport;
import com.gy.live.support.FakeLiveKitRoomClient;
import com.gy.live.support.FakeTossPaymentsClient;
import com.gy.live.support.IntegrationTest;
import com.jayway.jsonpath.JsonPath;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.servlet.http.Cookie;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;

/**
 * 운영 지표(Actuator Prometheus): 방송 중인 방송 수 · 시청자 수 · 후원 승인 실패 수, 그리고 지표 주소의 접근 제한.
 * LiveKit · 토스는 가짜라 실제 호출은 없다.
 */
@IntegrationTest
class ObservabilityTest {

	@Autowired
	MockMvc mockMvc;

	@Autowired
	MeterRegistry registry;

	@Autowired
	BroadcastLiveService liveService;

	@Autowired
	FakeLiveKitRoomClient liveKit;

	@Autowired
	FakeTossPaymentsClient toss;

	@Autowired
	JdbcTemplate jdbc;

	Cookie owner;

	@BeforeEach
	void setUp() throws Exception {
		liveKit.reset();
		toss.reset();
		owner = AuthSupport.signupNewUser(mockMvc, "지표방송주인");
	}

	private long liveBroadcast() throws Exception {
		String body = mockMvc.perform(post("/api/broadcasts").cookie(owner)
						.contentType(MediaType.APPLICATION_JSON)
						.content("""
								{"title":"지표 방송"}
								"""))
				.andReturn().getResponse().getContentAsString();
		long id = ((Number) JsonPath.read(body, "$.id")).longValue();
		mockMvc.perform(post("/api/broadcasts/{id}/start", id).cookie(owner)).andExpect(status().isOk());
		// 정리 작업은 시작한 지 유예 시간(테스트 200ms)이 지난 방송만 본다
		jdbc.update("update broadcasts set started_at = ? where id = ?",
				Timestamp.from(Instant.now().minus(1, ChronoUnit.HOURS)), id);
		return id;
	}

	private double gauge(String name) {
		return registry.get(name).gauge().value();
	}

	@Test
	@DisplayName("지표 주소는 METRICS_TOKEN Bearer가 맞을 때만 열린다(토큰 없음 · 틀린 토큰 401, 로그인 사용자 403)")
	void prometheusEndpointRequiresMetricsToken() throws Exception {
		mockMvc.perform(get("/actuator/prometheus")).andExpect(status().isUnauthorized());
		mockMvc.perform(get("/actuator/prometheus").header("Authorization", "Bearer wrong"))
				.andExpect(status().isUnauthorized());
		mockMvc.perform(get("/actuator/prometheus").cookie(owner)).andExpect(status().isForbidden());

		String body = mockMvc.perform(get("/actuator/prometheus")
						.header("Authorization", "Bearer " + IntegrationTest.METRICS_TOKEN))
				.andExpect(status().isOk())
				.andReturn().getResponse().getContentAsString();
		assertThat(body).contains("live_broadcasts_live", "live_viewers", "donation_confirm_failures_total");
	}

	@Test
	@DisplayName("LIVE 정리 주기에 방송 중인 방송 수와 방마다 시청자(viewer-) 수 합계를 지표로 남긴다")
	void liveAndViewerGauges() throws Exception {
		long id = liveBroadcast();
		String room = RoomNames.of(id);
		liveKit.join(room, RoomNames.broadcasterIdentity(ownerId()));
		liveKit.join(room, "viewer-a");
		liveKit.join(room, "viewer-b");

		liveService.reconcileLive();

		Long liveInDb = jdbc.queryForObject("select count(*) from broadcasts where status = 'LIVE'", Long.class);
		assertThat(gauge("live.broadcasts.live")).isEqualTo(liveInDb.doubleValue());
		// 가짜 LiveKit에는 이 방의 참가자만 있다(reset). 방송자는 시청자로 세지 않는다
		assertThat(gauge("live.viewers")).isEqualTo(2.0);
	}

	@Test
	@DisplayName("LiveKit 조회가 실패하면 시청자 수를 바꾸지 않는다(틀린 0을 남기지 않음)")
	void viewerGaugeKeptWhenLiveKitFails() throws Exception {
		long id = liveBroadcast();
		liveKit.join(RoomNames.of(id), RoomNames.broadcasterIdentity(ownerId()));
		liveKit.join(RoomNames.of(id), "viewer-a");
		liveService.reconcileLive();
		assertThat(gauge("live.viewers")).isEqualTo(1.0);

		liveKit.failHasParticipant = true;
		liveService.reconcileLive();

		assertThat(gauge("live.viewers")).isEqualTo(1.0);
	}

	@Test
	@DisplayName("후원 승인 실패를 이유별로 센다: 토스 거절 rejected, 결과 모름 unknown")
	void donationFailureCounter() throws Exception {
		long id = liveBroadcast();
		Cookie donor = AuthSupport.signupNewUser(mockMvc, "지표후원자");
		double rejectedBefore = failures("rejected");
		double unknownBefore = failures("unknown");

		toss.mode(FakeTossPaymentsClient.Mode.REJECT);
		confirm(donor, "pk_rejected", orderId(donor, id), 1000);
		toss.mode(FakeTossPaymentsClient.Mode.UNAVAILABLE);
		confirm(donor, "pk_unknown", orderId(donor, id), 1000);

		assertThat(failures("rejected") - rejectedBefore).isEqualTo(1.0);
		assertThat(failures("unknown") - unknownBefore).isEqualTo(1.0);
	}

	private double failures(String reason) {
		Counter counter = registry.find("donation.confirm.failures").tag("reason", reason).counter();
		return counter == null ? 0 : counter.count();
	}

	private long ownerId() throws Exception {
		String me = mockMvc.perform(get("/api/auth/me").cookie(owner)).andReturn().getResponse().getContentAsString();
		return ((Number) JsonPath.read(me, "$.id")).longValue();
	}

	private String orderId(Cookie donor, long broadcastId) throws Exception {
		String body = mockMvc.perform(post("/api/broadcasts/{id}/donations/orders", broadcastId).cookie(donor)
						.contentType(MediaType.APPLICATION_JSON)
						.content("""
								{"amount":1000,"message":"지표"}
								"""))
				.andExpect(status().isOk())
				.andReturn().getResponse().getContentAsString();
		return JsonPath.read(body, "$.orderId");
	}

	private void confirm(Cookie donor, String paymentKey, String orderId, int amount) throws Exception {
		mockMvc.perform(post("/api/donations/confirm").cookie(donor)
				.contentType(MediaType.APPLICATION_JSON)
				.content("""
						{"paymentKey":"%s","orderId":"%s","amount":%d}
						""".formatted(paymentKey, orderId, amount)));
	}
}
