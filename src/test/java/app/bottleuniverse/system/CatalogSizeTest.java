package app.bottleuniverse.system;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.dao.DataAccessResourceFailureException;

import java.time.Duration;
import java.util.Collections;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.LongSupplier;

import static org.assertj.core.api.Assertions.assertThat;

@Timeout(10)
class CatalogSizeTest {

    private static final Duration ALWAYS_RECOUNT = Duration.ZERO;
    private static final Duration LONG = Duration.ofHours(1);

    @Test
    void slowDatabaseDoesNotDelayTheAnswerOrPileUpCounts() throws Exception {
        CountDownLatch recounting = new CountDownLatch(1);
        CountDownLatch databaseIsBack = new CountDownLatch(1);
        AtomicInteger counts = new AtomicInteger();
        CatalogSize size = new CatalogSize(() -> {
            if (counts.incrementAndGet() == 1) {
                return 171_353L;
            }
            recounting.countDown();
            await(databaseIsBack);
            return 171_400L;
        }, ALWAYS_RECOUNT, LONG, LONG);

        size.current();
        size.current();
        recounting.await();
        try (ExecutorService callers = Executors.newVirtualThreadPerTaskExecutor()) {
            Callable<CatalogSize.Size> asked = size::current;
            for (Future<CatalogSize.Size> answer : callers.invokeAll(Collections.nCopies(50, asked))) {
                assertThat(answer.get().count()).isEqualTo(171_353L);
            }
        }
        assertThat(counts).as("처음 한 번과 뒤에서 도는 한 번").hasValue(2);

        databaseIsBack.countDown();
        while (size.current().count() != 171_400L) {
            Thread.sleep(5);
        }
    }

    @Test
    void oldCountIsNotReportedForeverWhenTheRecountNeverEnds() throws Exception {
        CountDownLatch never = new CountDownLatch(1);
        AtomicInteger counts = new AtomicInteger();
        CatalogSize size = new CatalogSize(() -> {
            if (counts.incrementAndGet() > 1) {
                await(never);
            }
            return 5L;
        }, ALWAYS_RECOUNT, Duration.ofMillis(300), Duration.ofMillis(20));

        assertThat(size.current().count()).isEqualTo(5L);
        while (size.current().error() == null) {
            Thread.sleep(5);
        }
        assertThat(size.current().error()).isEqualTo("catalog_counting");
        assertThat(size.current().count()).isZero();
        never.countDown();
    }

    @Test
    void freshCountIsReused() {
        AtomicInteger counts = new AtomicInteger();
        CatalogSize size = new CatalogSize(counts::incrementAndGet, LONG, LONG, LONG);

        for (int i = 0; i < 5; i++) {
            assertThat(size.current().count()).isEqualTo(1L);
        }
    }

    @Test
    void firstCountThatTakesTooLongIsNotMistakenForALostDatabase() {
        CountDownLatch never = new CountDownLatch(1);
        CatalogSize size = new CatalogSize(() -> {
            await(never);
            return 1L;
        }, LONG, LONG, Duration.ofMillis(50));

        assertThat(size.current().count()).isZero();
        assertThat(size.current().error()).isEqualTo("catalog_counting");
        never.countDown();
    }

    @Test
    void emptyOrLostCatalogIsCheckedAgainOnTheNextCall() {
        AtomicInteger counts = new AtomicInteger();
        LongSupplier counter = () -> switch (counts.incrementAndGet()) {
            case 1 -> throw new DataAccessResourceFailureException("connection refused");
            case 2 -> 0L;
            default -> 3L;
        };
        CatalogSize size = new CatalogSize(counter, LONG, LONG, LONG);

        assertThat(size.current().error()).isEqualTo("catalog_unavailable");
        assertThat(size.current().error()).isEqualTo("catalog_empty");
        assertThat(size.current()).satisfies(found -> {
            assertThat(found.count()).isEqualTo(3L);
            assertThat(found.error()).isNull();
        });
    }

    @Test
    void databaseLostAfterAGoodCountIsReportedOnceTheRecountFails() throws Exception {
        AtomicInteger counts = new AtomicInteger();
        CatalogSize size = new CatalogSize(() -> {
            if (counts.incrementAndGet() == 1) {
                return 5L;
            }
            throw new DataAccessResourceFailureException("connection refused");
        }, ALWAYS_RECOUNT, LONG, LONG);

        assertThat(size.current().count()).isEqualTo(5L);
        while (size.current().error() == null) {
            Thread.sleep(5);
        }
        assertThat(size.current().error()).isEqualTo("catalog_unavailable");
        assertThat(size.current().count()).isZero();
    }

    private static void await(CountDownLatch latch) {
        try {
            latch.await();
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
    }
}
