package app.bottleuniverse.system;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.dao.DataAccessResourceFailureException;

import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.LongSupplier;

import static org.assertj.core.api.Assertions.assertThat;

@Timeout(10)
class CatalogSizeTest {

    private static final Duration ALWAYS_RECOUNT = Duration.ZERO;
    private static final Duration LONG = Duration.ofHours(1);

    @Test
    void slowDatabaseDoesNotDelayTheAnswerOrPileUpCounts() throws Exception {
        CountDownLatch databaseIsBack = new CountDownLatch(1);
        AtomicInteger counts = new AtomicInteger();
        CatalogSize size = new CatalogSize(() -> {
            if (counts.incrementAndGet() == 1) {
                return 171_353L;
            }
            await(databaseIsBack);
            return 171_400L;
        }, ALWAYS_RECOUNT, LONG);

        for (int i = 0; i < 20; i++) {
            assertThat(size.current().count()).isEqualTo(171_353L);
        }
        assertThat(counts).as("처음 한 번과 뒤에서 도는 한 번").hasValueLessThanOrEqualTo(2);

        databaseIsBack.countDown();
        while (size.current().count() != 171_400L) {
            Thread.sleep(5);
        }
    }

    @Test
    void freshCountIsReused() {
        AtomicInteger counts = new AtomicInteger();
        CatalogSize size = new CatalogSize(counts::incrementAndGet, LONG, LONG);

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
        }, LONG, Duration.ofMillis(50));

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
        CatalogSize size = new CatalogSize(counter, LONG, LONG);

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
        }, ALWAYS_RECOUNT, LONG);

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
