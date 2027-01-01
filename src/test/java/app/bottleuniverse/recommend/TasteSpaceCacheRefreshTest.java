package app.bottleuniverse.recommend;

import app.bottleuniverse.review.ReviewRepository;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** 오래된 추천 스냅샷은 뒤에서 새로 읽고, 그동안의 요청은 이전 스냅샷으로 바로 답한다. */
@Timeout(30)
class TasteSpaceCacheRefreshTest {

    private final ReviewRepository repository = mock(ReviewRepository.class);
    private final AtomicInteger reads = new AtomicInteger();
    private final CountDownLatch secondReadStarted = new CountDownLatch(1);
    private final CountDownLatch secondReadEnds = new CountDownLatch(1);
    /** 읽자마자 오래된 것으로 친다. */
    private final TasteSpaceCacheService service = new TasteSpaceCacheService(repository, Duration.ZERO);

    @Test
    void requestsGetTheOldSnapshotUntilTheNewOneIsRead() throws Exception {
        secondReadWaits();

        assertThat(readNumber()).isEqualTo(1);
        assertThat(readNumber()).isEqualTo(1); // 새로 읽기 시작한다.
        secondReadStarted.await();
        assertThat(readNumber()).isEqualTo(1);
        assertThat(reads).as("한 번에 하나만 읽는다").hasValue(2);

        secondReadEnds.countDown();
        waitUntil(() -> readNumber() >= 2);
    }

    @Test
    void snapshotReadBeforeAReviewChangedDoesNotComeBack() throws Exception {
        secondReadWaits();
        readNumber();
        readNumber();
        secondReadStarted.await();

        service.evictAll(); // 새로 읽는 사이에 리뷰가 등록됐다.
        assertThat(readNumber()).isEqualTo(3);
        secondReadEnds.countDown();

        waitUntil(() -> refreshThreads() == 0);
        assertThat(readNumber()).isGreaterThanOrEqualTo(3);
        assertThat(service.cachedSnapshots()).isEqualTo(1);
    }

    @Test
    void failedRefreshKeepsTheOldSnapshotAndIsTriedAgain() throws Exception {
        when(repository.findActiveFlavorProfiles()).thenAnswer(call -> {
            int n = reads.incrementAndGet();
            if (n == 2) {
                throw new IllegalStateException("DB에 연결하지 못했다");
            }
            return profiles(n);
        });

        assertThat(readNumber()).isEqualTo(1);
        assertThat(readNumber()).isEqualTo(1);
        waitUntil(() -> reads.get() == 2 && refreshThreads() == 0);
        assertThat(readNumber()).isEqualTo(1);
        waitUntil(() -> readNumber() >= 3);
    }

    private void secondReadWaits() {
        when(repository.findActiveFlavorProfiles()).thenAnswer(call -> {
            int n = reads.incrementAndGet();
            if (n == 2) {
                secondReadStarted.countDown();
                secondReadEnds.await();
            }
            return profiles(n);
        });
    }

    private static List<ReviewRepository.FlavorProfile> profiles(int readNumber) {
        return List.of(new ReviewRepository.FlavorProfile(
                "p", "B", "위스키", false, null, Map.of("sweet", (double) readNumber), 1, 0));
    }

    /** 받은 스냅샷이 몇 번째로 읽은 것인지. */
    private int readNumber() {
        return service.getSnapshot(30).byProductId().get("p").averages().get("sweet").intValue();
    }

    private static long refreshThreads() {
        return Thread.getAllStackTraces().keySet().stream()
                .filter(thread -> thread.getName().equals("taste-space-refresh"))
                .count();
    }

    private static void waitUntil(BooleanSupplier condition) throws InterruptedException {
        while (!condition.getAsBoolean()) {
            Thread.sleep(1);
        }
    }
}
