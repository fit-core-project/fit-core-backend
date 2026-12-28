package com.fitcore.api.domain.trainer.privacy;

/**
 * 동의 철회 트랜잭션 안에서 발행한다. epoch 는 방금 끝난 동의의 세대다.
 * 받는 쪽은 epoch 이하의 공유만 지워야, 바로 다시 동의하고 만든 새 공유를 건드리지 않는다.
 */
public record ConsentWithdrawnEvent(String userId, ConsentPurpose purpose, long epoch) {
}
