package app.bottleuniverse.recommend;

import app.bottleuniverse.review.ReviewRepository;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.function.BooleanSupplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 2026-12-29에 운영 서버 전체를 멈춘 상황을 실제 연결 풀(HikariCP)로 되풀이한다.
 * 과정은 {@code docs/troubleshooting/02-virtual-thread-freeze.md}에 있다.
 */
@Timeout(60)
class TasteSpaceCacheFreezeTest {

    /** 가상 스레드를 실제로 돌리는 스레드 수. 운영 서버는 CPU가 2개라 2였다. */
    private static final int CARRIERS =
            Integer.getInteger("jdk.virtualThreadScheduler.parallelism", Runtime.getRuntime().availableProcessors());

    @Test
    void requestsWaitingForTheSnapshotLeaveRoomForOtherRequests() throws Exception {
        try (HikariDataSource pool = poolOfTwo()) {
            CountDownLatch reading = new CountDownLatch(1);
            CountDownLatch readingEnds = new CountDownLatch(1);
            ReviewRepository repository = mock(ReviewRepository.class);
            when(repository.findActiveFlavorProfiles()).thenAnswer(call -> {
                try (Connection connection = pool.getConnection()) {
                    reading.countDown();
                    readingEnds.await();
                    return List.of();
                }
            });
            TasteSpaceCacheService service = new TasteSpaceCacheService(repository);
            Connection lastConnection = pool.getConnection();
            List<Thread> requests = new ArrayList<>();
            List<Throwable> failures = new CopyOnWriteArrayList<>();
            Thread.Builder newRequest = Thread.ofVirtual().uncaughtExceptionHandler((thread, ex) -> failures.add(ex));

            // 추천 요청 하나가 DB 연결을 쥐고 스냅샷을 읽는다.
            requests.add(newRequest.start(() -> service.getSnapshot(30)));
            reading.await();
            // 다른 요청은 남은 연결이 없어 기다린다.
            Thread borrower = newRequest.start(() -> borrow(pool));
            requests.add(borrower);
            waitUntil(() -> pool.getHikariPoolMXBean().getThreadsAwaitingConnection() == 1 && isWaiting(borrower));
            // 그사이 추천 요청이 더 들어와 같은 스냅샷을 기다린다.
            for (int i = 1; i < CARRIERS; i++) {
                Thread waiting = newRequest.start(() -> service.getSnapshot(30));
                requests.add(waiting);
                waitUntil(() -> isWaiting(waiting));
            }

            lastConnection.close(); // 기다리던 요청이 받는다. 이 요청이 움직여야 연결 풀도 움직인다.
            readingEnds.countDown();

            boolean finished = true;
            for (Thread request : requests) {
                finished &= request.join(Duration.ofSeconds(finished ? 5 : 0));
            }
            // 멈췄다면 연결을 버려야 헛도는 스레드가 끝난다.
            pool.getHikariPoolMXBean().softEvictConnections();
            assertThat(finished).as("모든 요청이 끝난다").isTrue();
            assertThat(failures).as("예외로 끝난 요청").isEmpty();
            verify(repository).findActiveFlavorProfiles(); // 기다린 요청은 앞선 요청이 읽은 것을 쓴다.
        }
    }

    private static HikariDataSource poolOfTwo() throws SQLException {
        DataSource database = mock(DataSource.class);
        when(database.getConnection()).thenAnswer(call -> {
            Connection connection = mock(Connection.class);
            when(connection.isValid(anyInt())).thenReturn(true);
            return connection;
        });
        HikariConfig config = new HikariConfig();
        config.setDataSource(database);
        config.setMaximumPoolSize(2);
        return new HikariDataSource(config);
    }

    private static void borrow(HikariDataSource pool) {
        try (Connection connection = pool.getConnection()) {
            connection.isValid(1);
        } catch (SQLException ex) {
            throw new IllegalStateException(ex);
        }
    }

    private static boolean isWaiting(Thread thread) {
        return switch (thread.getState()) {
            case BLOCKED, WAITING, TIMED_WAITING -> true;
            default -> false;
        };
    }

    private static void waitUntil(BooleanSupplier condition) throws InterruptedException {
        while (!condition.getAsBoolean()) {
            Thread.sleep(1);
        }
    }
}
