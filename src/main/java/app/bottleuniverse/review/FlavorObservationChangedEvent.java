package app.bottleuniverse.review;

/**
 * {@code flavor_observations} 변경 트랜잭션 커밋 이후 {@code tasteSpace} 캐시를 무효화하기 위한 도메인 이벤트.
 */
public record FlavorObservationChangedEvent(String productId) {
}
