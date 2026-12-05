package com.gy.live.donation.toss;

import com.gy.live.global.config.AppProperties;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.Map;
import java.util.Optional;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

/** 토스페이먼츠 결제 승인(POST /v1/payments/confirm) · 주문 번호로 조회(GET /v1/payments/orders/{orderId}). 시크릿 키 Basic 인증. */
@Component
public class HttpTossPaymentsClient implements TossPaymentsClient {

	private final RestClient client;

	@Autowired
	public HttpTossPaymentsClient(AppProperties props) {
		this(props, "https://api.tosspayments.com");
	}

	/** 테스트용: 토스 대신 로컬 HTTP 서버로 보낸다. */
	HttpTossPaymentsClient(AppProperties props, String baseUrl) {
		String secret = props.toss() == null || props.toss().secretKey() == null ? "" : props.toss().secretKey();
		String basic = Base64.getEncoder().encodeToString((secret + ":").getBytes(StandardCharsets.UTF_8));
		SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
		factory.setConnectTimeout(Duration.ofSeconds(5));
		factory.setReadTimeout(Duration.ofSeconds(30));
		this.client = RestClient.builder()
				.baseUrl(baseUrl)
				.requestFactory(factory)
				.defaultHeader("Authorization", "Basic " + basic)
				.build();
	}

	@Override
	public TossPayment confirm(String paymentKey, String orderId, long amount) {
		try {
			return client.post()
					.uri("/v1/payments/confirm")
					// 같은 주문의 재요청은 토스도 한 번만 처리한다
					.header("Idempotency-Key", orderId)
					.contentType(MediaType.APPLICATION_JSON)
					.body(Map.of("paymentKey", paymentKey, "orderId", orderId, "amount", amount))
					.retrieve()
					.onStatus(HttpStatusCode::is4xxClientError, (req, res) -> {
						// 409(같은 멱등 키 요청이 아직 처리 중) · 429(요청 과다)는 토스가 승인했는지 알 수 없다.
						// 거절로 보고 PENDING으로 되돌리면 뒤늦게 승인된 결제를 정리 작업이 다시 보지 않는다
						boolean unknown = res.getStatusCode().value() == 409 || res.getStatusCode().value() == 429;
						throw new TossPaymentException("토스 결제 승인 " + (unknown ? "결과 모름: " : "거절: ")
								+ res.getStatusCode(), !unknown);
					})
					.body(TossPayment.class);
		} catch (TossPaymentException e) {
			throw e;
		} catch (RestClientException e) {
			throw new TossPaymentException("토스 결제 승인 실패: " + e.getMessage(), false);
		}
	}

	@Override
	public Optional<TossPayment> findByOrderId(String orderId) {
		try {
			return Optional.ofNullable(client.get()
					.uri("/v1/payments/orders/{orderId}", orderId)
					.retrieve()
					.body(TossPayment.class));
		} catch (HttpClientErrorException.NotFound e) {
			// NOT_FOUND_PAYMENT: 승인 요청이 토스에 닿지 않았다
			return Optional.empty();
		} catch (RestClientException e) {
			throw new TossPaymentException("토스 결제 조회 실패: " + e.getMessage(), false);
		}
	}
}
