package app.bottleuniverse.system;

import app.bottleuniverse.support.PostgresRedisTestcontainersBase;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.sql.Connection;
import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;

/** DB 연결이 끊기지 않은 채 응답만 멈춘 경우. 실제 드라이버와 연결 풀로 확인한다. */
@Timeout(60)
class CatalogSizeFrozenDatabaseTest extends PostgresRedisTestcontainersBase {

    @Test
    void countEndsAndRecoversWhenTheDatabaseStopsAnswering() throws Exception {
        try (Relay relay = new Relay(POSTGRES.getHost(), POSTGRES.getMappedPort(5432));
             HikariDataSource pool = pool(relay.port())) {
            CatalogSize size = new CatalogSize(CatalogSize.counterOf(pool, Duration.ofSeconds(1)),
                    Duration.ZERO, Duration.ofHours(1), Duration.ofSeconds(2));

            assertThat(size.current().error()).isNotEqualTo("catalog_unavailable");
            try (Connection connection = pool.getConnection()) {
                assertThat(connection.getNetworkTimeout()).as("다른 조회에는 제한이 남지 않는다").isZero();
            }

            relay.frozen = true;
            while (!"catalog_unavailable".equals(size.current().error())) {
                Thread.sleep(20);
            }

            relay.frozen = false;
            while ("catalog_unavailable".equals(size.current().error())) {
                Thread.sleep(20);
            }
        }
    }

    private static HikariDataSource pool(int port) {
        HikariConfig config = new HikariConfig();
        config.setJdbcUrl("jdbc:postgresql://127.0.0.1:" + port + "/" + POSTGRES.getDatabaseName());
        config.setUsername(POSTGRES.getUsername());
        config.setPassword(POSTGRES.getPassword());
        config.setMaximumPoolSize(1);
        config.setConnectionTimeout(1_000);
        config.addDataSourceProperty("cancelSignalTimeout", 1); // 조회를 취소하려는 연결도 멈춘다. 기본값은 10초다.
        return new HikariDataSource(config);
    }

    /** DB 앞의 중계기. {@code frozen}이면 연결은 그대로 둔 채 아무것도 전하지 않는다. */
    private static final class Relay implements AutoCloseable {

        private final ServerSocket server = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
        private volatile boolean frozen;

        private Relay(String host, int port) throws IOException {
            Thread.startVirtualThread(() -> {
                try {
                    while (true) {
                        Socket client = server.accept();
                        Socket database = new Socket(host, port);
                        Thread.startVirtualThread(() -> pass(client, database));
                        Thread.startVirtualThread(() -> pass(database, client));
                    }
                } catch (IOException ex) {
                    // 시험이 끝나 닫혔다.
                }
            });
        }

        private int port() {
            return server.getLocalPort();
        }

        private void pass(Socket from, Socket to) {
            try (from; to) {
                byte[] buffer = new byte[8192];
                for (int read; (read = from.getInputStream().read(buffer)) > 0; ) {
                    while (frozen) {
                        Thread.sleep(10);
                    }
                    to.getOutputStream().write(buffer, 0, read);
                }
            } catch (IOException | InterruptedException ex) {
                // 한쪽이 연결을 끊었다.
            }
        }

        @Override
        public void close() throws IOException {
            frozen = false;
            server.close();
        }
    }
}
