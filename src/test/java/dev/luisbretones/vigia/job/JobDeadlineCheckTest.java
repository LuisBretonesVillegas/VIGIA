package dev.luisbretones.vigia.job;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.sql.Connection;
import java.sql.Statement;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import javax.sql.DataSource;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import dev.luisbretones.vigia.persistence.JdbcRunStore;
import dev.luisbretones.vigia.persistence.JdbcWatchStore;
import dev.luisbretones.vigia.support.MutableClock;
import dev.luisbretones.vigia.support.TestPostgres;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;

/** Las horas van con su desfase de Madrid, como en JobScheduleTest. */
@ExtendWith(OutputCaptureExtension.class)
class JobDeadlineCheckTest {

	private static final ZoneId MADRID = ZoneId.of("Europe/Madrid");
	private static final Duration MICRO = Duration.ofNanos(1000);
	/**
	 * Primera vez que se ve el trabajo; con "0 2 * * *" y 2 h vence a las 04:00.
	 */
	private static final Instant VISTO = at("2027-06-10T00:20:00+02:00");
	private static final Instant PLAZO = at("2027-06-10T04:00:00+02:00");

	private TestPostgres database;
	private JobDefinition dump;

	@BeforeEach
	void preparar() {
		database = TestPostgres.migratedDatabase();
	}

	private static Instant at(String madrid) {
		return OffsetDateTime.parse(madrid).toInstant();
	}

	private static JobDefinition job(String id, String cron) {
		return new JobDefinition(id, JobSchedule.parse(cron, Duration.ofHours(2)));
	}

	private JobDefinition dump() {
		if (dump == null) {
			dump = job("dump", "0 2 * * *");
		}
		return dump;
	}

	/** Objetos nuevos sobre la misma base, como tras un arranque. */
	private JobDeadlineCheck arranque(Clock clock) {
		return new JobDeadlineCheck(new JdbcRunStore(database.app(), clock), new JdbcWatchStore(database.app()), clock);
	}

	private JobVerdict checkAt(Instant now, JobDefinition job) {
		return arranque(new MutableClock(now, MADRID)).check(job);
	}

	private JobVerdict checkAt(Instant now) {
		return checkAt(now, dump());
	}

	private void successAt(Instant received, String jobId, long run) {
		new JdbcRunStore(database.app(), new MutableClock(received, MADRID)).save(jobId, new UUID(0, run),
				RunOutcome.SUCCESS);
	}

	private void failAt(Instant received, long run) {
		new JdbcRunStore(database.app(), new MutableClock(received, MADRID)).save("dump", new UUID(0, run),
				RunOutcome.FAIL);
	}

	private Optional<Instant> failureAt(Instant now) {
		return arranque(new MutableClock(now, MADRID)).read(dump()).failure();
	}

	private void retireMissing(String... declared) {
		new JdbcWatchStore(database.app()).retireMissing(List.of(declared));
	}

	private Instant storedWatch(String jobId) {
		return new JdbcTemplate(database.owner()).queryForObject("SELECT watched_since FROM job_watch WHERE job_id = ?",
				(rs, n) -> rs.getObject(1, OffsetDateTime.class).toInstant(), jobId);
	}

	private int count(String table) {
		return new JdbcTemplate(database.owner()).queryForObject("SELECT count(*) FROM " + table, Integer.class);
	}

	@Test
	void justoAntesDelPlazoEstaEnPlazoYEnElOJustoDespuesVencido() {
		assertThat(checkAt(VISTO)).isEqualTo(new JobVerdict(false, PLAZO));

		assertThat(checkAt(PLAZO.minusNanos(1))).isEqualTo(new JobVerdict(false, PLAZO));
		assertThat(checkAt(PLAZO)).isEqualTo(new JobVerdict(true, PLAZO));
		assertThat(checkAt(PLAZO.plusNanos(1))).isEqualTo(new JobVerdict(true, PLAZO));
	}

	@Test
	void unExitoNuevoDevuelveElTrabajoAEnPlazo() {
		MutableClock clock = new MutableClock(VISTO, MADRID);
		JobDeadlineCheck check = arranque(clock);
		check.check(dump());
		clock.advance(Duration.ofHours(10));
		assertThat(check.check(dump()).overdue()).isTrue();

		successAt(clock.instant(), "dump", 1);

		assertThat(check.check(dump())).isEqualTo(new JobVerdict(false, at("2027-06-11T04:00:00+02:00")));
	}

	@Test
	void sinExitosElPlazoCuentaDesdeLaPrimeraVezQueSeVio() {
		checkAt(VISTO);

		assertThat(checkAt(at("2027-06-20T12:00:00+02:00"))).isEqualTo(new JobVerdict(true, PLAZO));
		assertThat(storedWatch("dump")).isEqualTo(VISTO);
	}

	@Test
	void unExitoAnteriorALaPrimeraVezQueSeVioNoAdelantaElPlazo() {
		successAt(at("2027-03-01T02:10:00+01:00"), "dump", 1);

		assertThat(checkAt(VISTO)).isEqualTo(new JobVerdict(false, PLAZO));
	}

	@ParameterizedTest
	@ValueSource(booleans = {false, true})
	void reiniciarSinExitosNoMueveElInicio(boolean retiraAlArrancar) {
		checkAt(VISTO);
		if (retiraAlArrancar) {
			retireMissing("dump");
		}

		assertThat(checkAt(at("2027-06-10T01:00:00+02:00"))).isEqualTo(new JobVerdict(false, PLAZO));
		assertThat(storedWatch("dump")).isEqualTo(VISTO);
	}

	@ParameterizedTest
	@ValueSource(booleans = {false, true})
	void reiniciarConExitosNoMueveElInicio(boolean retiraAlArrancar) {
		checkAt(VISTO);
		successAt(at("2027-06-10T02:20:00+02:00"), "dump", 1);
		if (retiraAlArrancar) {
			retireMissing("dump");
		}

		assertThat(checkAt(at("2027-06-10T12:00:00+02:00")))
				.isEqualTo(new JobVerdict(false, at("2027-06-11T04:00:00+02:00")));
		assertThat(storedWatch("dump")).isEqualTo(VISTO);
	}

	@ParameterizedTest
	@ValueSource(booleans = {false, true})
	void unTrabajoVencidoSinExitosSigueVencidoTrasReiniciar(boolean retiraAlArrancar) {
		checkAt(VISTO);
		assertThat(checkAt(PLAZO).overdue()).isTrue();

		for (String arranqueEn : List.of("2027-06-10T05:00:00+02:00", "2027-06-12T00:20:00+02:00")) {
			if (retiraAlArrancar) {
				retireMissing("dump");
			}
			assertThat(checkAt(at(arranqueEn))).isEqualTo(new JobVerdict(true, PLAZO));
			assertThat(storedWatch("dump")).isEqualTo(VISTO);
		}
	}

	@ParameterizedTest
	@ValueSource(booleans = {false, true})
	void unTrabajoVencidoConExitosSigueVencidoTrasReiniciar(boolean retiraAlArrancar) {
		Instant plazo = at("2027-06-11T04:00:00+02:00");
		checkAt(VISTO);
		successAt(at("2027-06-10T02:20:00+02:00"), "dump", 1);
		assertThat(checkAt(plazo).overdue()).isTrue();

		for (String arranqueEn : List.of("2027-06-11T05:00:00+02:00", "2027-06-13T00:20:00+02:00")) {
			if (retiraAlArrancar) {
				retireMissing("dump");
			}
			assertThat(checkAt(at(arranqueEn))).isEqualTo(new JobVerdict(true, plazo));
			assertThat(storedWatch("dump")).isEqualTo(VISTO);
		}
	}

	@Test
	void retiradoYDeclaradoOtraVezCuentaDesdeEseMomentoYUnReinicioYaNoLoMueve() {
		Instant marzo = at("2027-03-01T00:20:00+01:00");
		checkAt(marzo);
		successAt(at("2027-03-01T02:10:00+01:00"), "dump", 1);
		retireMissing();

		assertThat(checkAt(VISTO)).isEqualTo(new JobVerdict(false, PLAZO));
		assertThat(storedWatch("dump")).isEqualTo(VISTO);

		retireMissing("dump");
		assertThat(checkAt(at("2027-06-10T03:00:00+02:00"))).isEqualTo(new JobVerdict(false, PLAZO));
		assertThat(checkAt(at("2027-06-12T00:00:00+02:00"))).isEqualTo(new JobVerdict(true, PLAZO));
		assertThat(storedWatch("dump")).isEqualTo(VISTO);
	}

	@Test
	void sigueRetiradoAunqueHayaVariosReiniciosSinDeclararlo() {
		checkAt(at("2027-03-01T00:20:00+01:00"));
		JobDefinition otro = job("otro", "0 2 * * *");
		for (int arranque = 0; arranque < 3; arranque++) {
			retireMissing("otro");
			checkAt(at("2027-05-01T00:00:00+02:00"), otro);
		}

		assertThat(new JdbcTemplate(database.owner())
				.queryForObject("SELECT retired FROM job_watch WHERE job_id = 'dump'", Boolean.class)).isTrue();
		assertThat(checkAt(VISTO)).isEqualTo(new JobVerdict(false, PLAZO));
	}

	@Test
	void unInicioEnElFuturoSeCorrigeSeGuardaYNoRetrasaLaAlerta() {
		// el reloj iba adelantado y luego se corrige
		checkAt(at("2028-01-01T00:00:00+01:00"));

		assertThat(checkAt(VISTO)).isEqualTo(new JobVerdict(false, PLAZO));
		assertThat(storedWatch("dump")).isEqualTo(VISTO);

		assertThat(checkAt(PLAZO)).isEqualTo(new JobVerdict(true, PLAZO));
		assertThat(storedWatch("dump")).isEqualTo(VISTO);
	}

	@Test
	void enElCambioDeHoraDeMarzoElPlazoEsCorrecto() {
		JobDefinition job = job("noche", "30 2 * * *");
		// las 02:30 del día 28 no existen: se espera a las 03:00
		Instant plazo = at("2027-03-28T05:00:00+02:00");
		checkAt(at("2027-03-27T02:40:00+01:00"), job);

		assertThat(checkAt(plazo.minusNanos(1), job)).isEqualTo(new JobVerdict(false, plazo));
		assertThat(checkAt(plazo, job)).isEqualTo(new JobVerdict(true, plazo));
	}

	@Test
	void enElCambioDeHoraDeOctubreElPlazoEsCorrecto() {
		JobDefinition job = job("noche", "30 2 * * *");
		// la primera 02:30 (verano) más 2 h reales son las 03:30 de invierno
		Instant plazo = at("2027-10-31T03:30:00+01:00");
		checkAt(at("2027-10-30T02:40:00+02:00"), job);

		assertThat(checkAt(plazo.minusNanos(1), job)).isEqualTo(new JobVerdict(false, plazo));
		assertThat(checkAt(plazo, job)).isEqualTo(new JobVerdict(true, plazo));
	}

	@Test
	void unExitoAdelantadoCincoMinutosExactosCuenta() {
		Instant now = at("2027-06-10T01:56:00+02:00");
		checkAt(VISTO);
		successAt(now.plus(Duration.ofMinutes(5)), "dump", 1);

		assertThat(checkAt(now)).isEqualTo(new JobVerdict(false, at("2027-06-11T04:00:00+02:00")));
		assertThat(count("job_run_discarded")).isZero();
	}

	@Test
	void unExitoAdelantadoUnMicrosegundoMasSeDescarta() {
		Instant now = at("2027-06-10T01:56:00+02:00");
		checkAt(VISTO);
		successAt(now.plus(Duration.ofMinutes(5)).plus(MICRO), "dump", 1);

		assertThat(checkAt(now)).isEqualTo(new JobVerdict(false, PLAZO));
		assertThat(count("job_run_discarded")).isEqualTo(1);
	}

	@Test
	void unExitoFuturoNoCallaLaAlertaNiAhoraNiAlLlegarSuFechaNiTrasReiniciar() {
		Instant futuro = at("2027-07-01T02:10:00+02:00");
		checkAt(VISTO);
		successAt(futuro, "dump", 1);

		assertThat(checkAt(PLAZO)).isEqualTo(new JobVerdict(true, PLAZO));
		assertThat(checkAt(futuro.minusSeconds(1))).isEqualTo(new JobVerdict(true, PLAZO));
		assertThat(checkAt(futuro)).isEqualTo(new JobVerdict(true, PLAZO));
		retireMissing("dump");
		assertThat(checkAt(futuro.plusSeconds(3600))).isEqualTo(new JobVerdict(true, PLAZO));
	}

	@Test
	void descartarAvisaUnaVezConElTrabajoYLaCantidad(CapturedOutput output) {
		checkAt(VISTO);
		for (int run = 1; run <= 3; run++) {
			successAt(at("2027-07-01T02:10:00+02:00"), "dump", run);
		}

		checkAt(VISTO);
		checkAt(VISTO);

		List<String> warnings = output.getAll().lines()
				.filter(line -> line.contains("WARN") && line.contains("JobDeadlineCheck")).toList();
		assertThat(warnings).hasSize(1);
		String message = warnings.getFirst().substring(warnings.getFirst().indexOf("JobDeadlineCheck") + 16);
		assertThat(message).contains("dump").containsPattern("\\b3\\b");
	}

	@Test
	void sinNadaQueDescartarNoHayAviso(CapturedOutput output) {
		successAt(VISTO, "dump", 1);

		checkAt(VISTO);

		assertThat(output.getAll().lines().filter(line -> line.contains("JobDeadlineCheck"))).isEmpty();
	}

	@Test
	void laHoraSeLeeUnaSolaVezYAntesDeLeerLaBase() {
		List<String> calls = new ArrayList<>();
		Clock clock = new Clock() {
			@Override
			public ZoneId getZone() {
				return MADRID;
			}

			@Override
			public Clock withZone(ZoneId zone) {
				return this;
			}

			@Override
			public Instant instant() {
				calls.add("clock");
				return VISTO;
			}
		};
		JdbcRunStore runs = new JdbcRunStore(database.app(), new MutableClock(VISTO, MADRID));
		JdbcWatchStore watches = new JdbcWatchStore(database.app());
		// anotan el orden y delegan en los almacenes de verdad
		RunStore recordingRuns = new RunStore() {
			@Override
			public SaveResult save(String jobId, UUID runId, RunOutcome outcome, Instant finishedAt) {
				calls.add("save");
				return runs.save(jobId, runId, outcome, finishedAt);
			}

			@Override
			public Optional<Instant> lastSuccess(String jobId) {
				calls.add("lastSuccess");
				return runs.lastSuccess(jobId);
			}

			@Override
			public Optional<Instant> lastFailure(String jobId) {
				calls.add("lastFailure");
				return runs.lastFailure(jobId);
			}

			@Override
			public int discardFutureFailures(String jobId, Instant now) {
				calls.add("discardFailures");
				return runs.discardFutureFailures(jobId, now);
			}

			@Override
			public int discardFutureSuccesses(String jobId, Instant now) {
				calls.add("discard");
				return runs.discardFutureSuccesses(jobId, now);
			}
		};
		JobWatchStore recordingWatches = new JobWatchStore() {
			@Override
			public Instant watchedSince(String jobId, Instant now) {
				calls.add("watchedSince");
				return watches.watchedSince(jobId, now);
			}

			@Override
			public void retireMissing(Collection<String> declaredIds) {
				calls.add("retireMissing");
				watches.retireMissing(declaredIds);
			}
		};

		new JobDeadlineCheck(recordingRuns, recordingWatches, clock).check(dump());

		assertThat(calls).containsExactly("clock", "watchedSince", "lastFailure", "discard", "lastSuccess",
				"discardFailures");
	}

	@Test
	void unaBaseInalcanzableEsUnaExcepcionSinLaContrasena(CapturedOutput output) {
		String password = "clave-secreta-que-no-debe-salir";
		// el puerto 1 no lo escucha nadie
		DataSource unreachable = new DriverManagerDataSource("jdbc:postgresql://127.0.0.1:1/vigia", TestPostgres.APP,
				password);
		MutableClock clock = new MutableClock(VISTO, MADRID);
		JobDeadlineCheck check = new JobDeadlineCheck(new JdbcRunStore(unreachable, clock),
				new JdbcWatchStore(unreachable), clock);

		Throwable error = catchThrowable(() -> check.check(dump()));

		assertThat(error).isInstanceOf(DataAccessException.class);
		StringWriter trace = new StringWriter();
		error.printStackTrace(new PrintWriter(trace));
		assertThat(trace.toString()).doesNotContain(password);
		assertThat(output.getAll()).doesNotContain(password);
	}

	/** El fallo llega a mitad: el inicio ya se ha leído y las ejecuciones no. */
	@ParameterizedTest
	@ValueSource(strings = {"job_run", "job_watch"})
	void siNoSePuedeLeerUnaTablaNoHayVeredicto(String table) {
		checkAt(VISTO);
		new JdbcTemplate(database.owner()).execute("REVOKE SELECT ON " + table + " FROM " + TestPostgres.APP);

		assertThatThrownBy(() -> checkAt(PLAZO)).isInstanceOf(DataAccessException.class);
	}

	@Test
	void elMensajeDelErrorDeLaBaseNoSeEscribeEnElLog(CapturedOutput output) {
		IllegalStateException failure = new IllegalStateException("mensaje-con-datos-de-la-base");
		JobWatchStore broken = new JobWatchStore() {
			@Override
			public Instant watchedSince(String jobId, Instant now) {
				throw failure;
			}

			@Override
			public void retireMissing(Collection<String> declaredIds) {
				throw failure;
			}
		};
		MutableClock clock = new MutableClock(VISTO, MADRID);
		JobDeadlineCheck check = new JobDeadlineCheck(new JdbcRunStore(database.app(), clock), broken, clock);

		assertThatThrownBy(() -> check.check(dump())).isSameAs(failure);
		assertThat(output.getAll()).doesNotContain("mensaje-con-datos-de-la-base");
	}

	@Test
	void dosPrimerasComprobacionesALaVezNoFallanNiDuplicanLaFila() throws Exception {
		List<JobVerdict> verdicts = atTheSameTime("job_watch", () -> checkAt(VISTO), () -> checkAt(VISTO));

		assertThat(verdicts).containsExactly(new JobVerdict(false, PLAZO), new JobVerdict(false, PLAZO));
		assertThat(count("job_watch")).isEqualTo(1);
	}

	@Test
	void dosComprobacionesQueDescartanALaVezNoFallanNiDuplicanElDescarte() throws Exception {
		checkAt(VISTO);
		successAt(at("2027-07-01T02:10:00+02:00"), "dump", 1);

		List<JobVerdict> verdicts = atTheSameTime("job_run_discarded", () -> checkAt(VISTO), () -> checkAt(VISTO));

		assertThat(verdicts).containsExactly(new JobVerdict(false, PLAZO), new JobVerdict(false, PLAZO));
		assertThat(count("job_run_discarded")).isEqualTo(1);
	}

	@Test
	void unFalloCuentaSoloSiEsPosteriorAlInicioDeVigilancia() {
		checkAt(VISTO);
		failAt(VISTO.minus(MICRO), 1);
		failAt(VISTO, 2);
		assertThat(failureAt(VISTO)).isEmpty();

		failAt(VISTO.plus(MICRO), 3);

		assertThat(failureAt(VISTO.plus(MICRO))).contains(VISTO.plus(MICRO));
	}

	@Test
	void unFalloNoAnteriorAlUltimoExitoMandaYUnoAnteriorNo() {
		checkAt(VISTO);
		Instant success = at("2027-06-10T02:20:00+02:00");
		successAt(success, "dump", 1);
		failAt(success.minus(MICRO), 2);
		assertThat(failureAt(success)).isEmpty();

		// si coinciden en el microsegundo, manda el fallo
		failAt(success, 3);

		assertThat(failureAt(success)).contains(success);
	}

	@Test
	void unExitoFuturoDescartadoNoTapaUnFallo() {
		checkAt(VISTO);
		Instant failure = at("2027-06-10T02:20:00+02:00");
		failAt(failure, 1);
		successAt(at("2027-07-01T02:10:00+02:00"), "dump", 2);

		assertThat(failureAt(failure)).contains(failure);
	}

	@Test
	void unFalloHastaCincoMinutosPorDelanteNoSeDescarta() {
		checkAt(VISTO);
		Instant failure = VISTO.plus(Duration.ofMinutes(5));
		failAt(failure, 1);

		assertThat(failureAt(VISTO)).contains(failure);
		assertThat(failureAt(VISTO)).contains(failure);
		assertThat(count("job_run_discarded")).isZero();
	}

	private interface Call {
		JobVerdict run() throws Exception;
	}

	/** Con la tabla cerrada a escrituras, las dos llamadas se cruzan. */
	private List<JobVerdict> atTheSameTime(String table, Call first, Call second) throws Exception {
		dump();
		ExecutorService threads = Executors.newFixedThreadPool(2);
		try (Connection blocker = database.owner().getConnection(); Statement lock = blocker.createStatement()) {
			blocker.setAutoCommit(false);
			lock.execute("LOCK TABLE " + table + " IN EXCLUSIVE MODE");
			Future<JobVerdict> one = threads.submit(first::run);
			Future<JobVerdict> two = threads.submit(second::run);
			JdbcTemplate sql = new JdbcTemplate(database.owner());
			long limit = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
			// espera sin dormir, como en JdbcRunStoreTest
			while (System.nanoTime() < limit && !one.isDone() && !two.isDone() && sql
					.queryForObject("SELECT count(DISTINCT pid) FROM pg_locks WHERE NOT granted", Integer.class) < 2) {
				Thread.onSpinWait();
			}
			blocker.commit();
			return List.of(one.get(10, TimeUnit.SECONDS), two.get(10, TimeUnit.SECONDS));
		} finally {
			threads.shutdownNow();
		}
	}
}
