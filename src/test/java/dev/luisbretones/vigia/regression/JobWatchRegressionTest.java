package dev.luisbretones.vigia.regression;

import java.sql.Connection;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;

import dev.luisbretones.vigia.job.JobDeadlineCheck;
import dev.luisbretones.vigia.job.JobDefinition;
import dev.luisbretones.vigia.job.JobSchedule;
import dev.luisbretones.vigia.job.RunOutcome;
import dev.luisbretones.vigia.persistence.JdbcRunStore;
import dev.luisbretones.vigia.persistence.JdbcWatchStore;
import dev.luisbretones.vigia.support.MutableClock;
import dev.luisbretones.vigia.support.TestPostgres;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Casos que encontró la fase adversarial de la 2.0b2a. */
class JobWatchRegressionTest {

	private static final Instant AHORA = Instant.parse("2027-06-09T22:20:00Z");

	private TestPostgres database;
	private JdbcWatchStore watches;
	private JdbcTemplate sql;

	@BeforeEach
	void preparar() {
		database = TestPostgres.migratedDatabase();
		watches = new JdbcWatchStore(database.app());
		sql = new JdbcTemplate(database.owner());
	}

	/** En SQL, comparar con NULL hacía que no se retirase nadie, sin error. */
	@Test
	void unNuloEnLaListaDeDeclaradosSeRechazaSinCambiarNada() {
		watches.watchedSince("dump", AHORA);

		assertThatThrownBy(() -> watches.retireMissing(Arrays.asList("dump", null)))
				.isInstanceOf(IllegalArgumentException.class);

		assertThat(sql.queryForObject("SELECT retired FROM job_watch", Boolean.class)).isFalse();
	}

	/** Con horas distintas, la segunda llamada no puede mover el inicio. */
	@ParameterizedTest
	@ValueSource(booleans = {false, true})
	void dosLlamadasALaVezConHorasDistintasDejanLaPrimera(boolean retired) throws Exception {
		if (retired) {
			watches.watchedSince("dump", AHORA.minus(Duration.ofDays(90)));
			watches.retireMissing(List.of());
		}
		ExecutorService threads = Executors.newSingleThreadExecutor();
		// la primera escribe y no confirma: la segunda la encuentra a medias. Soltar
		// dos a la vez no fija cuál escribe antes
		try (Connection connection = database.app().getConnection()) {
			connection.setAutoCommit(false);
			JdbcWatchStore first = new JdbcWatchStore(new SingleConnectionDataSource(connection, true));
			assertThat(first.watchedSince("dump", AHORA)).isEqualTo(AHORA);
			Future<Instant> second = threads.submit(() -> watches.watchedSince("dump", AHORA.plusSeconds(3600)));
			waitForBlockedSessions(1);
			connection.commit();

			assertThat(second.get(60, TimeUnit.SECONDS)).isEqualTo(AHORA);
		} finally {
			threads.shutdownNow();
		}
		assertThat(watches.watchedSince("dump", AHORA.plusSeconds(7200))).isEqualTo(AHORA);
	}

	@Test
	void siNoSePuedeDescartarUnExitoFuturoNoHayVeredicto() {
		MutableClock clock = new MutableClock(AHORA, ZoneId.of("Europe/Madrid"));
		JobDefinition dump = new JobDefinition("dump", JobSchedule.parse("0 2 * * *", Duration.ofHours(2)));
		saveFutureSuccess(clock);
		sql.execute("REVOKE INSERT ON job_run_discarded FROM " + TestPostgres.APP);
		JobDeadlineCheck check = new JobDeadlineCheck(new JdbcRunStore(database.app(), clock), watches, clock);

		assertThatThrownBy(() -> check.check(dump)).isInstanceOf(DataAccessException.class);
	}

	@Test
	void elDescarteGuardaLaHoraEnQueSeHizo() {
		MutableClock clock = new MutableClock(AHORA, ZoneId.of("Europe/Madrid"));
		saveFutureSuccess(clock);

		new JdbcRunStore(database.app(), clock).discardFutureSuccesses("dump", AHORA);

		Instant saved = sql.queryForObject("SELECT discarded_at FROM job_run_discarded",
				(rs, n) -> rs.getObject(1, OffsetDateTime.class).toInstant());
		assertThat(saved).isEqualTo(AHORA);
	}

	private void saveFutureSuccess(Clock clock) {
		new JdbcRunStore(database.app(), Clock.offset(clock, Duration.ofDays(30))).save("dump", new UUID(0, 1),
				RunOutcome.SUCCESS);
	}

	/** Espera sin dormir, como en JdbcRunStoreTest. */
	private void waitForBlockedSessions(int expected) {
		long limit = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
		while (sql.queryForObject("SELECT count(DISTINCT pid) FROM pg_locks WHERE NOT granted",
				Integer.class) < expected) {
			assertThat(System.nanoTime()).as("las llamadas no se han cruzado a tiempo").isLessThan(limit);
			Thread.onSpinWait();
		}
	}
}
