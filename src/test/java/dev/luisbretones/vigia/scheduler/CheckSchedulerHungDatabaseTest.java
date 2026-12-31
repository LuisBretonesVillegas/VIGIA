package dev.luisbretones.vigia.scheduler;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

import com.zaxxer.hikari.HikariDataSource;
import org.junit.jupiter.api.Test;

import dev.luisbretones.vigia.check.CheckResult;
import dev.luisbretones.vigia.config.CheckDefinition;
import dev.luisbretones.vigia.config.CheckType;
import dev.luisbretones.vigia.persistence.JdbcDatabaseProbe;
import dev.luisbretones.vigia.persistence.JdbcStateStore;
import dev.luisbretones.vigia.support.RecordingNotifier;
import dev.luisbretones.vigia.support.TestPostgres;

import static dev.luisbretones.vigia.scheduler.DatabaseTaskTest.CAIDA;
import static dev.luisbretones.vigia.scheduler.DatabaseTaskTest.VUELTA;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * Una base colgada: acepta las conexiones y no contesta. Tarda segundos reales,
 * los de los tiempos del driver y del pool.
 */
class CheckSchedulerHungDatabaseTest {

	private static final Duration CONNECTION_TIMEOUT = Duration.ofSeconds(1);
	private static final Duration SOCKET_TIMEOUT = Duration.ofSeconds(1);
	private static final Duration MARGIN = Duration.ofSeconds(3);

	private final RecordingNotifier notifier = new RecordingNotifier();
	private volatile boolean serviceUp = true;

	@Test
	void conLaBaseColgadaElAvisoDeUnServicioSaleATiempoYElDeLaBaseTambien() throws IOException {
		TestPostgres database = TestPostgres.migratedDatabase();
		AtomicInteger answered = new AtomicInteger();
		try (FreezingProxy proxy = new FreezingProxy(database.port());
				HikariDataSource pool = pool(
						database.url().replace(":" + database.port() + "/", ":" + proxy.port() + "/"))) {
			CheckScheduler scheduler = new CheckScheduler(notifier, new JdbcStateStore(pool), new AcceleratedExecutor(),
					definition -> () -> serviceUp ? CheckResult.ok(1, "ok") : CheckResult.failure(1, "HTTP 500"));
			try {
				scheduler.start(List.of(new CheckDefinition("web", CheckType.HTTP, "https://ejemplo.com", 1, 1)),
						Map.of());
				JdbcDatabaseProbe probe = new JdbcDatabaseProbe(pool);
				scheduler.watchDatabase(() -> {
					probe.run();
					answered.incrementAndGet();
				}, new AcceleratedExecutor());
				await().atMost(Duration.ofSeconds(10)).until(() -> answered.get() >= 2);
				assertThat(notifier.attempts).isEmpty();

				proxy.freeze();
				serviceUp = false;

				await().atMost(CONNECTION_TIMEOUT.plus(SOCKET_TIMEOUT).plus(MARGIN))
						.until(() -> notifier.delivered.stream().anyMatch(text -> text.contains("web está DOWN")));
				await().atMost(Duration.ofSeconds(20)).until(() -> notifier.delivered.contains(CAIDA));

				proxy.thaw();
				await().atMost(Duration.ofSeconds(20)).until(() -> notifier.delivered.contains(VUELTA));
				assertThat(notifier.delivered).hasSize(3);
			} finally {
				proxy.thaw();
				scheduler.stop();
			}
		}
	}

	/** Como application.properties, con tiempos cortos. */
	private static HikariDataSource pool(String url) {
		HikariDataSource pool = new HikariDataSource();
		pool.setJdbcUrl(url);
		pool.setUsername(TestPostgres.APP);
		pool.setPassword(TestPostgres.APP_PASSWORD);
		pool.setMaximumPoolSize(3);
		pool.setConnectionTimeout(CONNECTION_TIMEOUT.toMillis());
		pool.addDataSourceProperty("connectTimeout", String.valueOf(SOCKET_TIMEOUT.toSeconds()));
		pool.addDataSourceProperty("socketTimeout", String.valueOf(SOCKET_TIMEOUT.toSeconds()));
		return pool;
	}

	/** Lleva a la base hasta que se congela: entonces no pasa ni un byte. */
	private static final class FreezingProxy implements AutoCloseable {
		private final int target;
		private final ServerSocket server;
		private final List<Socket> sockets = new CopyOnWriteArrayList<>();
		private final ExecutorService threads = Executors.newVirtualThreadPerTaskExecutor();
		private volatile CountDownLatch gate = new CountDownLatch(0);

		FreezingProxy(int target) throws IOException {
			this.target = target;
			this.server = new ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"));
			threads.submit(acceptConnections());
		}

		int port() {
			return server.getLocalPort();
		}

		void freeze() {
			gate = new CountDownLatch(1);
		}

		void thaw() {
			gate.countDown();
		}

		private Callable<Void> acceptConnections() {
			return () -> {
				while (!server.isClosed()) {
					Socket client = server.accept();
					Socket postgres = new Socket("127.0.0.1", target);
					sockets.add(client);
					sockets.add(postgres);
					threads.submit(copy(client, postgres));
					threads.submit(copy(postgres, client));
				}
				return null;
			};
		}

		private Callable<Void> copy(Socket from, Socket to) {
			return () -> {
				try (from; to) {
					InputStream in = from.getInputStream();
					OutputStream out = to.getOutputStream();
					byte[] buffer = new byte[8192];
					for (int read = in.read(buffer); read != -1; read = in.read(buffer)) {
						gate.await();
						out.write(buffer, 0, read);
						out.flush();
					}
				}
				return null;
			};
		}

		@Override
		public void close() throws IOException {
			server.close();
			for (Socket socket : sockets) {
				socket.close();
			}
			threads.shutdownNow();
		}
	}
}
