package com.gy.live.donation.toss;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.gy.live.donation.toss.TossPaymentsClient.TossPaymentException;
import com.gy.live.global.config.AppProperties;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 토스 HTTP 응답을 "거절(승인 안 됨이 확실)"과 "결과 모름"으로 제대로 나누는지.
 * 실제 토스 대신 로컬 HTTP 서버(임의 포트)를 쓴다.
 */
class HttpTossPaymentsClientTest {

	private HttpServer server;
	private HttpTossPaymentsClient client;
	private volatile int status;
	private volatile String body;

	@BeforeEach
	void setUp() throws IOException {
		server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
		server.createContext("/", exchange -> {
			byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
			exchange.getResponseHeaders().add("Content-Type", "application/json");
			exchange.sendResponseHeaders(status, bytes.length);
			try (OutputStream out = exchange.getResponseBody()) {
				out.write(bytes);
			}
		});
		server.start();
		// 생성자 대신 목: AppProperties에 설정 묶음이 늘어도 이 테스트는 그대로 둔다
		AppProperties props = mock(AppProperties.class);
		when(props.toss()).thenReturn(new AppProperties.Toss("test_ck_x", "test_sk_x"));
		client = new HttpTossPaymentsClient(props, "http://127.0.0.1:" + server.getAddress().getPort());
	}

	@AfterEach
	void tearDown() {
		server.stop(0);
	}

	private void respond(int status, String body) {
		this.status = status;
		this.body = body;
	}

	@Test
	@DisplayName("400(카드 거절 등)은 거절: 승인되지 않은 것이 확실하다")
	void badRequestIsRejected() {
		respond(400, "{\"code\":\"REJECT_CARD_PAYMENT\",\"message\":\"거절\"}");
		assertThatThrownBy(() -> client.confirm("pk", "order-1", 1000))
				.isInstanceOfSatisfying(TossPaymentException.class, e -> assertThat(e.rejected()).isTrue());
	}

	@Test
	@DisplayName("409(같은 멱등 키 요청이 아직 처리 중)는 결과 모름: 토스가 곧 승인할 수 있다")
	void idempotentRequestProcessingIsUnknown() {
		respond(409, "{\"code\":\"IDEMPOTENT_REQUEST_PROCESSING\",\"message\":\"처리 중\"}");
		assertThatThrownBy(() -> client.confirm("pk", "order-1", 1000))
				.isInstanceOfSatisfying(TossPaymentException.class, e -> assertThat(e.rejected()).isFalse());
	}

	@Test
	@DisplayName("429(요청 과다)는 결과 모름: 승인 여부를 알 수 없다")
	void tooManyRequestsIsUnknown() {
		respond(429, "{\"code\":\"TOO_MANY_REQUESTS\",\"message\":\"과다\"}");
		assertThatThrownBy(() -> client.confirm("pk", "order-1", 1000))
				.isInstanceOfSatisfying(TossPaymentException.class, e -> assertThat(e.rejected()).isFalse());
	}

	@Test
	@DisplayName("500은 결과 모름")
	void serverErrorIsUnknown() {
		respond(500, "{\"code\":\"FAILED_INTERNAL_SYSTEM_PROCESSING\",\"message\":\"오류\"}");
		assertThatThrownBy(() -> client.confirm("pk", "order-1", 1000))
				.isInstanceOfSatisfying(TossPaymentException.class, e -> assertThat(e.rejected()).isFalse());
	}

	@Test
	@DisplayName("승인 성공 응답을 읽는다")
	void confirmOk() {
		respond(200, "{\"paymentKey\":\"pk\",\"orderId\":\"order-1\",\"status\":\"DONE\",\"totalAmount\":1000}");
		assertThat(client.confirm("pk", "order-1", 1000))
				.isEqualTo(new TossPaymentsClient.TossPayment("pk", "order-1", "DONE", 1000));
	}

	@Test
	@DisplayName("주문 조회 404는 결제 없음(빈 값)")
	void findNotFoundIsEmpty() {
		respond(404, "{\"code\":\"NOT_FOUND_PAYMENT\",\"message\":\"없음\"}");
		assertThat(client.findByOrderId("order-1")).isEmpty();
	}
}
