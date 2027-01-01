package dev.luisbretones.vigia;

import java.io.IOException;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ScheduledExecutorService;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.mockito.MockedConstruction;
import org.springframework.boot.DefaultApplicationArguments;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DelegatingDataSource;
import org.springframework.mock.env.MockEnvironment;

import dev.luisbretones.vigia.scheduler.CheckScheduler;
import dev.luisbretones.vigia.support.TestPostgres;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mockConstruction;

/**
 * El arranque real, con el planificador sustituido para quedarse con la sonda y
 * el executor sin esperar 30 s.
 */
class VigiaRunnerDatabaseWatchTest {

	@TempDir
	Path tempDir;

	private volatile boolean broken;

	@Test
	void alArrancarDejaProgramadaUnaSondaQueEscribeEnLaBaseReal() throws IOException {
		Path config = Files.writeString(tempDir.resolve("checks.yml"), """
				checks:
				  - name: web
				    type: http
				    target: http://127.0.0.1:9/
				    interval_seconds: 3600
				    failures_before_alert: 3
				""");
		TestPostgres database = TestPostgres.migratedDatabase();
		// rota, la conexión se sigue obteniendo y soltando bien: solo fallan las
		// consultas
		DelegatingDataSource app = new DelegatingDataSource(database.app()) {
			@Override
			public Connection getConnection() throws SQLException {
				return failingQueries(super.getConnection());
			}
		};
		VigiaRunner runner = new VigiaRunner(new MockEnvironment().withProperty("vigia.config", config.toString()),
				Flyway.configure().dataSource(database.app()).load(), app);
		List<Object> checkExecutors = new ArrayList<>();

		try (MockedConstruction<CheckScheduler> schedulers = mockConstruction(CheckScheduler.class,
				(mock, context) -> checkExecutors.add(context.arguments().get(2)))) {
			ScheduledExecutorService databaseExecutor = null;
			try {
				runner.run(new DefaultApplicationArguments());

				CheckScheduler scheduler = schedulers.constructed().getFirst();
				ArgumentCaptor<Runnable> probe = ArgumentCaptor.forClass(Runnable.class);
				ArgumentCaptor<ScheduledExecutorService> executor = ArgumentCaptor
						.forClass(ScheduledExecutorService.class);
				InOrder order = inOrder(scheduler);
				order.verify(scheduler).start(anyList(), anyMap());
				order.verify(scheduler).watchDatabase(probe.capture(), executor.capture());
				databaseExecutor = executor.getValue();

				assertThat(databaseExecutor).isNotNull().isNotSameAs(checkExecutors.getFirst());
				assertOneThread(databaseExecutor);
				JdbcTemplate owner = new JdbcTemplate(database.owner());
				owner.update("UPDATE database_probe SET checked_at = '2000-01-01T00:00:00Z'");
				assertThatCode(probe.getValue()::run).doesNotThrowAnyException();
				assertThat(
						owner.queryForObject("SELECT checked_at FROM database_probe", OffsetDateTime.class).getYear())
						.isGreaterThan(2000);
				broken = true;
				assertThatThrownBy(probe.getValue()::run).isNotNull();
				// responde a las lecturas pero no deja escribir: también es un fallo
				broken = false;
				owner.execute("REVOKE UPDATE (checked_at) ON database_probe FROM " + TestPostgres.APP);
				assertThatThrownBy(probe.getValue()::run).isNotNull();
			} finally {
				runner.destroy();
				checkExecutors.forEach(executor -> ((ScheduledExecutorService) executor).shutdownNow());
				if (databaseExecutor != null) {
					databaseExecutor.shutdownNow();
				}
			}
		}
	}

	private Connection failingQueries(Connection real) {
		return (Connection) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[]{Connection.class},
				(proxy, method, args) -> {
					boolean query = method.getName().equals("createStatement")
							|| method.getName().startsWith("prepare");
					if (broken && query) {
						throw new SQLException("consulta fallida (simulado)", "57014");
					}
					return method.invoke(real, args);
				});
	}

	private static void assertOneThread(ScheduledExecutorService executor) {
		CountDownLatch first = new CountDownLatch(1);
		CountDownLatch release = new CountDownLatch(1);
		CountDownLatch second = new CountDownLatch(1);
		executor.submit(() -> {
			first.countDown();
			release.await();
			return null;
		});
		executor.submit(second::countDown);
		await().atMost(Duration.ofSeconds(5)).until(() -> first.getCount() == 0);
		await().during(Duration.ofMillis(200)).atMost(Duration.ofSeconds(2)).until(() -> second.getCount() == 1);
		release.countDown();
		await().atMost(Duration.ofSeconds(5)).until(() -> second.getCount() == 0);
	}
}
