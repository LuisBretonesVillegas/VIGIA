package dev.luisbretones.vigia.persistence;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.jdbc.datasource.AbstractDataSource;

import dev.luisbretones.vigia.state.SavedState;
import dev.luisbretones.vigia.state.ServiceStatus;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * Con un hilo por check, una caída general no puede quedarse con todas las
 * conexiones: dejaría sin la suya a la sonda y a los trabajos.
 */
@Timeout(30)
class JdbcStateStoreConcurrencyTest {

	private static final int CHECKS = 6;

	@Test
	void losChecksUsanDosConexionesComoMuchoYNingunGuardadoSePierde() throws InterruptedException {
		AtomicInteger open = new AtomicInteger();
		AtomicInteger together = new AtomicInteger();
		AtomicInteger asked = new AtomicInteger();
		CountDownLatch hung = new CountDownLatch(1);
		JdbcStateStore store = new JdbcStateStore(new AbstractDataSource() {
			@Override
			public Connection getConnection() throws SQLException {
				asked.incrementAndGet();
				together.accumulateAndGet(open.incrementAndGet(), Math::max);
				try {
					hung.await();
				} catch (InterruptedException e) {
					Thread.currentThread().interrupt();
				} finally {
					open.decrementAndGet();
				}
				throw new SQLException("base caída (simulado)");
			}

			@Override
			public Connection getConnection(String username, String password) throws SQLException {
				return getConnection();
			}
		});
		ExecutorService threads = Executors.newFixedThreadPool(CHECKS);
		try {
			for (int i = 0; i < CHECKS; i++) {
				String name = "web" + i;
				threads.submit(() -> store.save(name, new SavedState(ServiceStatus.DOWN, "aviso")));
			}
			await().until(() -> open.get() >= 2);
			await().pollDelay(300, TimeUnit.MILLISECONDS).until(() -> true);
			assertThat(together.get()).isEqualTo(2);

			hung.countDown();
			threads.shutdown();
			assertThat(threads.awaitTermination(10, TimeUnit.SECONDS)).isTrue();

			// el turno se suelta también cuando el guardado falla
			assertThat(asked.get()).isEqualTo(CHECKS);
			assertThat(together.get()).isEqualTo(2);
		} finally {
			threads.shutdownNow();
		}
	}
}
