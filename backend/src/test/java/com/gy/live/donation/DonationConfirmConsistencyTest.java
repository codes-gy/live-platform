package com.gy.live.donation;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.reset;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.gy.live.support.AuthSupport;
import com.gy.live.support.FakeLiveKitRoomClient;
import com.gy.live.support.FakeTossPaymentsClient;
import com.gy.live.support.IntegrationTest;
import com.jayway.jsonpath.JsonPath;
import jakarta.servlet.http.Cookie;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 후원 승인의 잠금 · 정합성을 실제 PostgreSQL로 확인한다.
 * 토스 응답을 기다리는 동안 주문 행을 잠그지 않는지, 동시 승인 · 커밋 실패 뒤에도 한 번만 적립되는지.
 */
@IntegrationTest
class DonationConfirmConsistencyTest {

	@Autowired
	MockMvc mockMvc;

	@Autowired
	FakeLiveKitRoomClient liveKit;

	@Autowired
	FakeTossPaymentsClient toss;

	@Autowired
	JdbcTemplate jdbc;

	@Autowired
	TransactionTemplate tx;

	@Autowired
	DonationService donationService;

	@MockitoSpyBean
	DonationRepository donationRepository;

	ExecutorService pool = Executors.newFixedThreadPool(2);
	Cookie owner;
	Cookie donor;
	long broadcastId;

	@BeforeEach
	void setUp() throws Exception {
		liveKit.reset();
		toss.reset();
		owner = AuthSupport.signupNewUser(mockMvc, "방송주인");
		donor = AuthSupport.signupNewUser(mockMvc, "후원자");
		String body = mockMvc.perform(post("/api/broadcasts").cookie(owner)
						.contentType(MediaType.APPLICATION_JSON)
						.content("{\"title\":\"후원 방송\"}"))
				.andReturn().getResponse().getContentAsString();
		broadcastId = ((Number) JsonPath.read(body, "$.id")).longValue();
		mockMvc.perform(post("/api/broadcasts/{id}/start", broadcastId).cookie(owner)).andExpect(status().isOk());
	}

	@AfterEach
	void tearDown() {
		toss.reset();
		pool.shutdownNow();
	}

	private String orderId(int amount) throws Exception {
		String body = mockMvc.perform(post("/api/broadcasts/{id}/donations/orders", broadcastId).cookie(donor)
						.contentType(MediaType.APPLICATION_JSON)
						.content("{\"amount\":%d}".formatted(amount)))
				.andExpect(status().isOk())
				.andReturn().getResponse().getContentAsString();
		return JsonPath.read(body, "$.orderId");
	}

	private ResultActions confirm(String paymentKey, String orderId, int amount) throws Exception {
		return mockMvc.perform(post("/api/donations/confirm").cookie(donor)
				.contentType(MediaType.APPLICATION_JSON)
				.content("""
						{"paymentKey":"%s","orderId":"%s","amount":%d}
						""".formatted(paymentKey, orderId, amount)));
	}

	private void expectSummary(int total, int count) throws Exception {
		mockMvc.perform(get("/api/broadcasts/{id}/donations", broadcastId))
				.andExpect(jsonPath("$.totalAmount").value(total))
				.andExpect(jsonPath("$.count").value(count));
	}

	@Test
	@DisplayName("토스 응답을 기다리는 동안 주문 행 잠금을 붙잡지 않는다")
	void tossCallDoesNotHoldRowLock() throws Exception {
		String orderId = orderId(3000);
		CountDownLatch inToss = new CountDownLatch(1);
		CountDownLatch release = new CountDownLatch(1);
		toss.beforeConfirm(() -> {
			inToss.countDown();
			await(release);
		});

		Future<Integer> confirming = pool.submit(() ->
				confirm("pk-" + UUID.randomUUID(), orderId, 3000).andReturn().getResponse().getStatus());
		assertThat(inToss.await(10, TimeUnit.SECONDS)).isTrue();

		// 토스가 응답하지 않는 동안 다른 트랜잭션이 같은 행을 바로 잠글 수 있어야 한다(잠겨 있으면 NOWAIT가 실패)
		Throwable lockError = null;
		try {
			tx.executeWithoutResult(s -> jdbc.queryForList(
					"select id from donations where order_id = ? for update nowait", orderId));
		} catch (RuntimeException e) {
			lockError = e;
		}
		release.countDown();

		assertThat(lockError).as("토스 호출 중 주문 행이 잠겨 있다").isNull();
		assertThat(confirming.get(10, TimeUnit.SECONDS)).isEqualTo(200);
		expectSummary(3000, 1);
	}

	@Test
	@DisplayName("같은 주문의 승인 요청이 동시에 와도 토스는 한 번만 부르고 한 번만 적립한다")
	void concurrentConfirmCallsTossOnce() throws Exception {
		String orderId = orderId(2000);
		String paymentKey = "pk-" + UUID.randomUUID();
		CountDownLatch inToss = new CountDownLatch(1);
		CountDownLatch release = new CountDownLatch(1);
		toss.beforeConfirm(() -> {
			inToss.countDown();
			await(release);
		});

		List<Future<Integer>> results = new ArrayList<>();
		results.add(pool.submit(() -> confirm(paymentKey, orderId, 2000).andReturn().getResponse().getStatus()));
		assertThat(inToss.await(10, TimeUnit.SECONDS)).isTrue();
		// 첫 요청이 토스 응답을 기다리는 중에 두 번째 요청
		results.add(pool.submit(() -> confirm(paymentKey, orderId, 2000).andReturn().getResponse().getStatus()));
		int second = results.get(1).get(10, TimeUnit.SECONDS);
		release.countDown();
		int first = results.get(0).get(10, TimeUnit.SECONDS);

		assertThat(first).isEqualTo(200);
		// 두 번째는 토스를 다시 부르지 않고 "결과 확인 중"으로 답한다
		assertThat(second).isEqualTo(504);
		assertThat(toss.calls()).isEqualTo(1);
		expectSummary(2000, 1);
	}

	@Test
	@DisplayName("토스는 승인했는데 결과 커밋이 실패해도 재시도 · 정리 작업으로 한 번만 적립한다")
	void commitFailureAfterTossApprovalIsRecovered() throws Exception {
		String orderId = orderId(5000);
		String paymentKey = "pk-" + UUID.randomUUID();
		// 토스 승인 뒤 적립을 반영하는 flush에서 DB 오류
		doThrow(new IllegalStateException("커밋 실패 흉내")).when(donationRepository).flush();

		confirm(paymentKey, orderId, 5000).andExpect(status().isInternalServerError());
		reset(donationRepository);
		expectSummary(0, 0);
		assertThat(toss.calls()).isEqualTo(1);

		// 사용자가 곧바로 새로고침해도 토스를 다시 부르지 않고 "확인 중"
		confirm(paymentKey, orderId, 5000).andExpect(status().isGatewayTimeout())
				.andExpect(jsonPath("$.code").value("PAYMENT_PENDING"));
		assertThat(toss.calls()).isEqualTo(1);

		// 정리 작업이 토스 조회로 승인된 결제를 찾아 적립한다
		assertThat(donationService.reconcileConfirming(Duration.ZERO)).isEqualTo(1);
		expectSummary(5000, 1);

		// 그 뒤 같은 결제로 다시 와도 한 번만 적립된 결과를 돌려준다
		confirm(paymentKey, orderId, 5000).andExpect(status().isOk());
		assertThat(toss.calls()).isEqualTo(1);
		expectSummary(5000, 1);
	}

	private static void await(CountDownLatch latch) {
		try {
			latch.await(10, TimeUnit.SECONDS);
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
		}
	}
}
