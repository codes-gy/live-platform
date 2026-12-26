package com.gy.live.broadcast;

import com.gy.live.broadcast.dto.BroadcastInfoRequest;
import com.gy.live.broadcast.dto.BroadcastResponse;
import com.gy.live.donation.DonationRepository;
import com.gy.live.global.error.BusinessException;
import com.gy.live.global.error.ErrorCode;
import com.gy.live.global.web.PageResponse;
import com.gy.live.user.User;
import com.gy.live.user.UserRepository;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class BroadcastService {

	static final int MAX_PAGE_SIZE = 50;

	private final BroadcastRepository broadcastRepository;
	private final UserRepository userRepository;
	private final DonationRepository donationRepository;

	public BroadcastService(BroadcastRepository broadcastRepository, UserRepository userRepository,
			DonationRepository donationRepository) {
		this.broadcastRepository = broadcastRepository;
		this.userRepository = userRepository;
		this.donationRepository = donationRepository;
	}

	@Transactional
	public BroadcastResponse create(Long userId, BroadcastInfoRequest request) {
		User owner = userRepository.findById(userId)
				.orElseThrow(() -> new BusinessException(ErrorCode.UNAUTHORIZED));
		Broadcast broadcast = broadcastRepository.save(
				new Broadcast(owner, request.normalizedTitle(), request.normalizedDescription()));
		return BroadcastResponse.from(broadcast);
	}

	@Transactional(readOnly = true)
	public PageResponse<BroadcastResponse> search(BroadcastStatus status, Long ownerId, int page, int size) {
		PageRequest pageable = PageRequest.of(Math.max(page, 0), Math.clamp(size, 1, MAX_PAGE_SIZE),
				Sort.by(Sort.Direction.DESC, "createdAt").and(Sort.by(Sort.Direction.DESC, "id")));
		return PageResponse.of(broadcastRepository.search(status, ownerId, pageable), BroadcastResponse::from);
	}

	@Transactional(readOnly = true)
	public BroadcastResponse get(Long broadcastId) {
		return BroadcastResponse.from(find(broadcastId));
	}

	@Transactional
	public BroadcastResponse update(Long userId, Long broadcastId, BroadcastInfoRequest request) {
		Broadcast broadcast = lockOwned(userId, broadcastId);
		broadcast.updateInfo(request.normalizedTitle(), request.normalizedDescription());
		return BroadcastResponse.from(broadcast);
	}

	/**
	 * 돈이 오갔거나(DONE) 오갔을 수 있는(CONFIRMING) 후원이 있으면 삭제하지 않는다.
	 * 승인 전 주문을 먼저 지우고 나서 확인해야, 그 사이 승인을 시작한 주문을 놓치지 않는다(거절하면 함께 롤백).
	 */
	@Transactional
	public void delete(Long userId, Long broadcastId) {
		Broadcast broadcast = lockOwned(userId, broadcastId);
		broadcast.checkDeletable();
		donationRepository.deletePending(broadcastId);
		if (donationRepository.existsByBroadcastId(broadcastId)) {
			throw new BusinessException(ErrorCode.BROADCAST_HAS_DONATIONS);
		}
		broadcastRepository.delete(broadcast);
	}

	/** 수정 · 삭제 · 송출 제어의 공통 관문: 방송이 있고, 요청한 사람이 소유자여야 한다. */
	Broadcast findOwned(Long userId, Long broadcastId) {
		return requireOwner(find(broadcastId), userId);
	}

	/** 방송 중 소유자만 하는 일(썸네일 올리기 등)의 관문 */
	public void requireLiveOwned(Long userId, Long broadcastId) {
		findOwned(userId, broadcastId).checkLive();
	}

	/**
	 * findOwned에 행 잠금을 더한 것. 상태를 바꾸거나(시작 · 종료) 엔티티 전체를 다시 쓰는(수정 · 삭제) 요청끼리
	 * 직렬화해, 수정이 동시에 끝난 종료를 LIVE로 되돌려 쓰는 일을 막는다.
	 */
	Broadcast lockOwned(Long userId, Long broadcastId) {
		return requireOwner(broadcastRepository.findForUpdateById(broadcastId)
				.orElseThrow(() -> new BusinessException(ErrorCode.BROADCAST_NOT_FOUND)), userId);
	}

	private static Broadcast requireOwner(Broadcast broadcast, Long userId) {
		if (!broadcast.isOwnedBy(userId)) {
			throw new BusinessException(ErrorCode.NOT_BROADCAST_OWNER);
		}
		return broadcast;
	}

	private Broadcast find(Long broadcastId) {
		return broadcastRepository.findWithOwnerById(broadcastId)
				.orElseThrow(() -> new BusinessException(ErrorCode.BROADCAST_NOT_FOUND));
	}
}
