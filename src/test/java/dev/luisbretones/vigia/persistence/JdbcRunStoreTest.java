package dev.luisbretones.vigia.persistence;

import java.io.IOException;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.net.ServerSocket;
import java.sql.Connection;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.TimeZone;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

import javax.sql.DataSource;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.AbstractDataSource;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import dev.luisbretones.vigia.job.JobSchedule;
import dev.luisbretones.vigia.job.RunOutcome;
import dev.luisbretones.vigia.job.SaveResult;
import dev.luisbretones.vigia.support.MutableClock;
import dev.luisbretones.vigia.support.TestPostgres;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;

class JdbcRunStoreTest {

	private static final ZoneId MADRID = ZoneId.of("Europe/Madrid");
	/** Lejos de la hora real: si se usa now(), se nota. */
	private static final Instant INICIO = Instant.parse("2001-06-10T00:20:00.123Z");
	private static final UUID RUN = UUID.fromString("00000000-0000-0000-0000-000000000001");
	private static final UUID OTRO_RUN = UUID.fromString("00000000-0000-0000-0000-000000000002");

	private record Row(String outcome, Instant receivedAt) {
	}

	private TestPostgres database;
	private MutableClock clock;
	private JdbcRunStore store;

	@BeforeEach
	void crearStore() {
		database = TestPostgres.migratedDatabase();
		clock = new MutableClock(INICIO, MADRID);
		store = new JdbcRunStore(database.app(), clock);
	}

	private JdbcRunStore storeAt(Instant instant) {
		return new JdbcRunStore(database.app(), new MutableClock(instant, MADRID));
	}

	/** Lee las filas sin pasar por JdbcRunStore. */
	private List<Row> rows(String jobId) {
		return new JdbcTemplate(database.owner()).query(
				"SELECT outcome, received_at FROM job_run WHERE job_id = ? ORDER BY received_at",
				(rs, n) -> new Row(rs.getString(1), rs.getObject(2, OffsetDateTime.class).toInstant()), jobId);
	}

	@Test
	void sinExitosNoHayUltimoExito() {
		assertThat(store.lastSuccess("dump")).isEmpty();

		store.save("dump", RUN, RunOutcome.FAIL);

		assertThat(store.lastSuccess("dump")).isEmpty();
	}

	@ParameterizedTest
	@EnumSource(RunOutcome.class)
	void unRunIdNuevoDaNewYGuardaLaHoraDelReloj(RunOutcome outcome) {
		assertThat(store.save("dump", RUN, outcome)).isEqualTo(SaveResult.NEW);

		assertThat(rows("dump")).containsExactly(new Row(outcome.name(), INICIO));
		if (outcome == RunOutcome.SUCCESS) {
			assertThat(store.lastSuccess("dump")).contains(INICIO);
		} else {
			assertThat(store.lastSuccess("dump")).isEmpty();
		}
	}

	@ParameterizedTest
	@EnumSource(RunOutcome.class)
	void repetirConElMismoResultadoDaRepeatedSameYNoCambiaNada(RunOutcome outcome) {
		store.save("dump", RUN, outcome);
		clock.advance(Duration.ofHours(5));

		assertThat(store.save("dump", RUN, outcome)).isEqualTo(SaveResult.REPEATED_SAME);
		assertThat(store.save("dump", RUN, outcome)).isEqualTo(SaveResult.REPEATED_SAME);

		assertThat(rows("dump")).containsExactly(new Row(outcome.name(), INICIO));
		if (outcome == RunOutcome.SUCCESS) {
			assertThat(store.lastSuccess("dump")).contains(INICIO);
		} else {
			assertThat(store.lastSuccess("dump")).isEmpty();
		}
	}

	@Test
	void unSuccessDespuesDeUnFailDaRepeatedDifferentYNoEsUnExito() {
		store.save("dump", RUN, RunOutcome.FAIL);
		clock.advance(Duration.ofHours(1));

		assertThat(store.save("dump", RUN, RunOutcome.SUCCESS)).isEqualTo(SaveResult.REPEATED_DIFFERENT);

		assertThat(rows("dump")).containsExactly(new Row("FAIL", INICIO));
		assertThat(store.lastSuccess("dump")).isEmpty();
	}

	@Test
	void unFailDespuesDeUnSuccessDaRepeatedDifferentYConservaElExito() {
		store.save("dump", RUN, RunOutcome.SUCCESS);
		clock.advance(Duration.ofHours(1));

		assertThat(store.save("dump", RUN, RunOutcome.FAIL)).isEqualTo(SaveResult.REPEATED_DIFFERENT);

		assertThat(rows("dump")).containsExactly(new Row("SUCCESS", INICIO));
		assertThat(store.lastSuccess("dump")).contains(INICIO);
	}

	@Test
	void trasUnReinicioElUltimoExitoDaElMismoPlazo() {
		store.save("dump", RUN, RunOutcome.SUCCESS);
		Instant before = store.lastSuccess("dump").orElseThrow();

		Instant after = storeAt(INICIO.plus(Duration.ofDays(3))).lastSuccess("dump").orElseThrow();

		assertThat(after).isEqualTo(before).isEqualTo(INICIO);
		JobSchedule schedule = JobSchedule.parse("0 2 * * *", Duration.ofHours(2));
		assertThat(schedule.deadlineAfter(after)).isEqualTo(schedule.deadlineAfter(before))
				.isEqualTo(Instant.parse("2001-06-11T02:00:00Z"));
	}

	@Test
	void elUltimoExitoEsElMasRecienteAunqueSeInsertenEnOtroOrdenYHayaUnFailDespues() {
		Instant newest = INICIO.plus(Duration.ofDays(2));
		storeAt(newest).save("dump", new UUID(0, 10), RunOutcome.SUCCESS);
		storeAt(INICIO).save("dump", new UUID(0, 30), RunOutcome.SUCCESS);
		storeAt(INICIO.plus(Duration.ofDays(1))).save("dump", new UUID(0, 20), RunOutcome.SUCCESS);
		storeAt(newest.plus(Duration.ofDays(1))).save("dump", new UUID(0, 40), RunOutcome.FAIL);

		assertThat(store.lastSuccess("dump")).contains(newest);
	}

	@Test
	void elExitoDeUnTrabajoNoCuentaParaOtroAunqueCompartanRunId() {
		assertThat(store.save("dump", RUN, RunOutcome.SUCCESS)).isEqualTo(SaveResult.NEW);
		assertThat(store.lastSuccess("vzdump")).isEmpty();

		clock.advance(Duration.ofHours(1));
		assertThat(store.save("vzdump", RUN, RunOutcome.FAIL)).isEqualTo(SaveResult.NEW);
		assertThat(store.save("DUMP", RUN, RunOutcome.SUCCESS)).isEqualTo(SaveResult.NEW);
		assertThat(store.save("rsync", OTRO_RUN, RunOutcome.FAIL)).isEqualTo(SaveResult.NEW);

		assertThat(store.lastSuccess("dump")).contains(INICIO);
		assertThat(store.lastSuccess("vzdump")).isEmpty();
		assertThat(store.lastSuccess("rsync")).isEmpty();
	}

	@ParameterizedTest
	@CsvSource({"SUCCESS, SUCCESS", "FAIL, FAIL", "SUCCESS, FAIL", "FAIL, SUCCESS"})
	void dosEnviosALaVezDejanUnaFilaYSoloUnNew(RunOutcome first, RunOutcome second) throws Exception {
		JdbcRunStore other = storeAt(INICIO);
		ExecutorService threads = Executors.newFixedThreadPool(2);
		try (Connection blocker = database.owner().getConnection(); Statement lock = blocker.createStatement()) {
			// Con la tabla cerrada a escrituras, los dos envíos se cruzan seguro.
			blocker.setAutoCommit(false);
			lock.execute("LOCK TABLE job_run IN EXCLUSIVE MODE");

			Future<SaveResult> one = threads.submit(() -> store.save("dump", RUN, first));
			Future<SaveResult> two = threads.submit(() -> other.save("dump", RUN, second));
			waitForTwoBlockedSessions(one, two);
			blocker.commit();

			SaveResult repeated = first == second ? SaveResult.REPEATED_SAME : SaveResult.REPEATED_DIFFERENT;
			SaveResult resultOne = one.get(10, TimeUnit.SECONDS);
			SaveResult resultTwo = two.get(10, TimeUnit.SECONDS);
			assertThat(List.of(resultOne, resultTwo)).containsExactlyInAnyOrder(SaveResult.NEW, repeated);
			RunOutcome winner = resultOne == SaveResult.NEW ? first : second;
			assertThat(rows("dump")).containsExactly(new Row(winner.name(), INICIO));
		} finally {
			threads.shutdownNow();
		}
	}

	/**
	 * Espera, sin dormir, a que los dos estén parados en la base. Sigue al cabo de
	 * 5 s o si alguno ya terminó: las comprobaciones del test deciden.
	 */
	private void waitForTwoBlockedSessions(Future<?> one, Future<?> two) {
		JdbcTemplate sql = new JdbcTemplate(database.owner());
		long limit = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
		while (System.nanoTime() < limit && !one.isDone() && !two.isDone()) {
			// pg_locks, porque pg_stat_activity oculta las sesiones de otros roles.
			Integer blocked = sql.queryForObject("SELECT count(DISTINCT pid) FROM pg_locks WHERE NOT granted",
					Integer.class);
			if (blocked >= 2) {
				return;
			}
		}
	}

	@ParameterizedTest
	@ValueSource(strings = {"O'Brien", "\"comillas\"", "x'; DROP TABLE job_run; --", "' OR '1'='1", "%", "_", "barra\\",
			"$1 ? :name {}", "ñandú 🔴", "dos\nlíneas"})
	void unJobIdHostilSeGuardaLiteral(String jobId) {
		storeAt(INICIO.minusSeconds(60)).save("vecino", RUN, RunOutcome.SUCCESS);

		assertThat(store.save(jobId, RUN, RunOutcome.SUCCESS)).isEqualTo(SaveResult.NEW);

		assertThat(new JdbcTemplate(database.owner()).queryForList("SELECT job_id FROM job_run ORDER BY received_at",
				String.class)).containsExactly("vecino", jobId);
		assertThat(store.lastSuccess(jobId)).contains(INICIO);
		assertThat(store.lastSuccess("vecino")).contains(INICIO.minusSeconds(60));
	}

	@Test
	void laHoraGuardadaNoDependeDeLaZonaDeLaJvm() {
		TimeZone previous = TimeZone.getDefault();
		try {
			TimeZone.setDefault(TimeZone.getTimeZone("Pacific/Kiritimati"));
			store.save("dump", RUN, RunOutcome.SUCCESS);

			TimeZone.setDefault(TimeZone.getTimeZone("America/New_York"));

			assertThat(storeAt(INICIO).lastSuccess("dump")).contains(INICIO);
			assertThat(rows("dump")).containsExactly(new Row("SUCCESS", INICIO));
		} finally {
			TimeZone.setDefault(previous);
		}
	}

	@Test
	void sinFallosNoHayUltimoFallo() {
		assertThat(store.lastFailure("dump")).isEmpty();

		store.save("dump", RUN, RunOutcome.SUCCESS);

		assertThat(store.lastFailure("dump")).isEmpty();
	}

	@Test
	void elUltimoFalloEsElMasRecienteYNoCuentaExitosNiOtrosTrabajos() {
		Instant newest = INICIO.plus(Duration.ofDays(2));
		storeAt(newest).save("dump", new UUID(0, 10), RunOutcome.FAIL);
		storeAt(INICIO).save("dump", new UUID(0, 30), RunOutcome.FAIL);
		storeAt(newest.plus(Duration.ofDays(1))).save("dump", new UUID(0, 20), RunOutcome.SUCCESS);
		storeAt(newest.plus(Duration.ofDays(2))).save("vzdump", new UUID(0, 40), RunOutcome.FAIL);

		assertThat(store.lastFailure("dump")).contains(newest);
	}

	@Test
	void unFalloDescartadoNoCuentaYVuelveElAnterior() {
		storeAt(INICIO).save("dump", RUN, RunOutcome.FAIL);
		storeAt(INICIO.plus(Duration.ofDays(30))).save("dump", OTRO_RUN, RunOutcome.FAIL);

		assertThat(store.discardFutureFailures("dump", INICIO)).isEqualTo(1);

		assertThat(store.lastFailure("dump")).contains(INICIO);
	}

	@Test
	void unFailSeDescartaSoloPasadosLosCincoMinutos() {
		Instant limit = INICIO.plus(Duration.ofMinutes(5));
		storeAt(limit).save("dump", RUN, RunOutcome.FAIL);
		assertThat(store.discardFutureFailures("dump", INICIO)).isZero();
		assertThat(store.lastFailure("dump")).contains(limit);

		storeAt(limit.plusNanos(1000)).save("dump", OTRO_RUN, RunOutcome.FAIL);

		assertThat(store.discardFutureFailures("dump", INICIO)).isEqualTo(1);
		assertThat(store.lastFailure("dump")).contains(limit);
	}

	@Test
	void cadaDescarteTocaSoloSuResultadoYSuTrabajo() {
		Instant future = INICIO.plus(Duration.ofDays(30));
		storeAt(future).save("dump", RUN, RunOutcome.FAIL);
		storeAt(future).save("dump", OTRO_RUN, RunOutcome.SUCCESS);
		storeAt(future).save("vzdump", RUN, RunOutcome.FAIL);

		assertThat(store.discardFutureSuccesses("dump", INICIO)).isEqualTo(1);
		assertThat(store.lastFailure("dump")).contains(future);
		assertThat(store.discardFutureFailures("dump", INICIO)).isEqualTo(1);

		assertThat(store.discardFutureFailures("dump", INICIO)).isZero();
		assertThat(store.lastFailure("dump")).isEmpty();
		assertThat(store.lastFailure("vzdump")).contains(future);
	}

	@ParameterizedTest
	@ValueSource(strings = {"O'Brien", "x'; DROP TABLE job_run; --", "' OR '1'='1", "%", "_"})
	void elUltimoFalloDeUnJobIdHostilEsSoloElSuyo(String jobId) {
		storeAt(INICIO.plusSeconds(60)).save("vecino", RUN, RunOutcome.FAIL);
		assertThat(store.lastFailure(jobId)).isEmpty();

		store.save(jobId, RUN, RunOutcome.FAIL);

		assertThat(store.lastFailure(jobId)).contains(INICIO);
	}

	static Stream<Arguments> argumentosQueFaltan() {
		return Stream.of(Arguments.of(null, RUN, RunOutcome.SUCCESS), Arguments.of("", RUN, RunOutcome.SUCCESS),
				Arguments.of("dump", null, RunOutcome.SUCCESS), Arguments.of("dump", RUN, null));
	}

	@ParameterizedTest
	@MethodSource("argumentosQueFaltan")
	void unDatoNuloOVacioSeRechazaSinLlegarALaBase(String jobId, UUID runId, RunOutcome outcome) {
		AtomicInteger connections = new AtomicInteger();
		DataSource forbidden = new AbstractDataSource() {
			@Override
			public Connection getConnection() {
				connections.incrementAndGet();
				throw new AssertionError("no debía pedir una conexión");
			}

			@Override
			public Connection getConnection(String user, String password) {
				return getConnection();
			}
		};
		JdbcRunStore unreachable = new JdbcRunStore(forbidden, clock);

		assertThatThrownBy(() -> unreachable.save(jobId, runId, outcome)).isInstanceOf(IllegalArgumentException.class)
				.hasMessageMatching("(?s).*\\S.*");
		assertThat(connections).hasValue(0);
	}

	@ParameterizedTest
	@ValueSource(strings = {"save", "lastSuccess", "lastFailure", "discardFutureFailures"})
	@ExtendWith(OutputCaptureExtension.class)
	void unFalloDeConexionNoEnseñaLaContrasena(String operation, CapturedOutput output) throws IOException {
		String password = "clave-secreta-que-no-debe-salir";
		int closedPort;
		try (ServerSocket socket = new ServerSocket(0)) {
			closedPort = socket.getLocalPort();
		}
		JdbcRunStore unreachable = new JdbcRunStore(new DriverManagerDataSource(
				"jdbc:postgresql://127.0.0.1:" + closedPort + "/vigia", TestPostgres.APP, password), clock);

		Throwable error = catchThrowable(() -> {
			if (operation.equals("save")) {
				unreachable.save("dump", RUN, RunOutcome.SUCCESS);
			} else if (operation.equals("lastSuccess")) {
				unreachable.lastSuccess("dump");
			} else if (operation.equals("lastFailure")) {
				unreachable.lastFailure("dump");
			} else {
				unreachable.discardFutureFailures("dump", INICIO);
			}
		});

		assertThat(error).isInstanceOf(DataAccessException.class);
		StringWriter trace = new StringWriter();
		error.printStackTrace(new PrintWriter(trace));
		assertThat(trace.toString()).doesNotContain(password);
		assertThat(output.getAll()).doesNotContain(password);
	}
}
