package com.gy.live.global.error;

import com.gy.live.global.ratelimit.RateLimitedException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.servlet.resource.NoResourceFoundException;

@RestControllerAdvice
public class GlobalExceptionHandler {

	private static final Logger log = LoggerFactory.getLogger(GlobalExceptionHandler.class);

	@ExceptionHandler(BusinessException.class)
	ResponseEntity<ErrorResponse> handleBusiness(BusinessException e) {
		return respond(e.errorCode(), e.errorCode().message());
	}

	@ExceptionHandler(RateLimitedException.class)
	ResponseEntity<ErrorResponse> handleRateLimited(RateLimitedException e) {
		return ResponseEntity.status(e.errorCode().status())
				.header(HttpHeaders.RETRY_AFTER, String.valueOf(e.retryAfterSeconds()))
				.contentType(MediaType.APPLICATION_JSON)
				.body(ErrorResponse.of(e.errorCode(), e.userMessage()));
	}

	@ExceptionHandler(MethodArgumentNotValidException.class)
	ResponseEntity<ErrorResponse> handleValidation(MethodArgumentNotValidException e) {
		String message = e.getBindingResult().getFieldErrors().stream()
				.findFirst()
				.map(fieldError -> fieldError.getDefaultMessage())
				.orElse(ErrorCode.INVALID_INPUT.message());
		return respond(ErrorCode.INVALID_INPUT, message);
	}

	@ExceptionHandler(HttpMessageNotReadableException.class)
	ResponseEntity<ErrorResponse> handleUnreadable(HttpMessageNotReadableException e) {
		return respond(ErrorCode.INVALID_INPUT, ErrorCode.INVALID_INPUT.message());
	}

	/** 경로 · 쿼리 파라미터의 형식이 틀린 경우. 예) status=FOO, /api/broadcasts/abc */
	@ExceptionHandler(MethodArgumentTypeMismatchException.class)
	ResponseEntity<ErrorResponse> handleTypeMismatch(MethodArgumentTypeMismatchException e) {
		return respond(ErrorCode.INVALID_INPUT, "'" + e.getName() + "' 값의 형식이 올바르지 않습니다.");
	}

	@ExceptionHandler(NoResourceFoundException.class)
	ResponseEntity<ErrorResponse> handleNoResource(NoResourceFoundException e) {
		return respond(ErrorCode.NOT_FOUND, ErrorCode.NOT_FOUND.message());
	}

	@ExceptionHandler(Exception.class)
	ResponseEntity<ErrorResponse> handleUnexpected(Exception e) {
		// 405 · 415 같은 스프링 MVC 예외는 상태 코드를 들고 있다. 서버 오류(500)로 뭉개지 않는다
		if (e instanceof org.springframework.web.ErrorResponse framework && framework.getStatusCode().is4xxClientError()) {
			return ResponseEntity.status(framework.getStatusCode()).contentType(MediaType.APPLICATION_JSON)
					.body(ErrorResponse.of(ErrorCode.UNSUPPORTED_REQUEST));
		}
		log.error("처리하지 못한 예외", e);
		return respond(ErrorCode.INTERNAL_ERROR, ErrorCode.INTERNAL_ERROR.message());
	}

	/** 형식을 JSON으로 못 박는다. 그래야 SSE 요청(Accept: text/event-stream)의 오류도 406 대신 원래 상태로 나간다. */
	private ResponseEntity<ErrorResponse> respond(ErrorCode code, String message) {
		return ResponseEntity.status(code.status()).contentType(MediaType.APPLICATION_JSON)
				.body(ErrorResponse.of(code, message));
	}
}
