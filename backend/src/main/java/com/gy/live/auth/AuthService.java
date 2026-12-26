package com.gy.live.auth;

import com.gy.live.auth.dto.LoginRequest;
import com.gy.live.auth.dto.SignupRequest;
import com.gy.live.global.error.BusinessException;
import com.gy.live.global.error.ErrorCode;
import com.gy.live.user.User;
import com.gy.live.user.UserRepository;
import java.util.Locale;
import java.util.Optional;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class AuthService {

	private final UserRepository userRepository;
	private final PasswordEncoder passwordEncoder;
	private final LoginAttemptLimiter loginLimiter;

	public AuthService(UserRepository userRepository, PasswordEncoder passwordEncoder,
			LoginAttemptLimiter loginLimiter) {
		this.userRepository = userRepository;
		this.passwordEncoder = passwordEncoder;
		this.loginLimiter = loginLimiter;
	}

	@Transactional
	public User signup(SignupRequest request) {
		String email = normalize(request.email());
		if (userRepository.existsByEmail(email)) {
			throw new BusinessException(ErrorCode.DUPLICATE_EMAIL);
		}
		try {
			return userRepository.saveAndFlush(
					new User(email, passwordEncoder.encode(request.password()), request.nickname().strip()));
		} catch (DataIntegrityViolationException e) {
			// 같은 이메일로 동시에 가입하면 존재 확인을 둘 다 통과할 수 있다. 유니크 제약이 마지막 방어선이다.
			throw new BusinessException(ErrorCode.DUPLICATE_EMAIL);
		}
	}

	/**
	 * 계정이나 접속 IP의 실패가 한도에 닿으면 비밀번호를 확인하지 않고 429로 거절한다.
	 * 읽기 한 번뿐이라 트랜잭션을 두지 않는다. 두면 Redis를 기다리는 동안 DB 커넥션을 붙잡는다.
	 */
	public User login(LoginRequest request, String clientIp) {
		String email = normalize(request.email());
		loginLimiter.begin(email, clientIp);
		Optional<User> user;
		try {
			user = userRepository.findByEmail(email)
					.filter(found -> passwordEncoder.matches(request.password(), found.getPasswordHash()));
		} catch (RuntimeException e) {
			loginLimiter.cancelled(email, clientIp);
			throw e;
		}
		if (user.isEmpty()) {
			throw new BusinessException(ErrorCode.LOGIN_FAILED);
		}
		loginLimiter.succeeded(email, clientIp);
		return user.get();
	}

	@Transactional(readOnly = true)
	public User me(Long userId) {
		// 토큰은 유효해도 계정이 사라졌을 수 있다. 그때는 다시 로그인하게 401로 돌려준다.
		return userRepository.findById(userId)
				.orElseThrow(() -> new BusinessException(ErrorCode.UNAUTHORIZED));
	}

	private String normalize(String email) {
		return email.strip().toLowerCase(Locale.ROOT);
	}
}
