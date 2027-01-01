package dev.luisbretones.vigia.scheduler;

import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.jdbc.core.JdbcTemplate;

import dev.luisbretones.vigia.job.JobDefinition;
import dev.luisbretones.vigia.job.JobState;
import dev.luisbretones.vigia.job.JobStateStore;
import dev.luisbretones.vigia.job.RunOutcome;
import dev.luisbretones.vigia.job.RunStore;
import dev.luisbretones.vigia.job.SaveResult;
import dev.luisbretones.vigia.state.ServiceStatus;

import static dev.luisbretones.vigia.job.RunOutcome.FAIL;
import static dev.luisbretones.vigia.job.RunOutcome.SUCCESS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** El mismo run_id con dos resultados: se registra y avisa. */
@ExtendWith(OutputCaptureExtension.class)
class RunReceiverTest extends JobTaskFixture {

	private static final String SECRET = "jdbc:postgresql://db/vigia?password=clave-secreta";
	private static final String CAIDA = caida("10/06/2027 04:00");
	private static final String VERDE = recuperado("11/06/2027 04:00");
	private static final UUID RUN = UUID.fromString("11111111-2222-3333-4444-555555555555");
	private static final UUID OTHER = UUID.fromString("66666666-7777-8888-9999-000000000000");

	private boolean saveFails;
	private Runnable duringRead = () -> {
	};
	private RuntimeException runSaveError;
	private JobTask task;
	private RunReceiver receiver;

	/** Tarea y receptor nuevos, con almacenes que se pueden romper. */
	private void start(JobDefinition job) {
		RunStore runs = runStore();
		JobStateStore states = stateStore();
		RunStore breakableRuns = new RunStore() {
			@Override
			public SaveResult save(String jobId, UUID runId, RunOutcome outcome, Instant finishedAt) {
				if (runSaveError != null) {
					throw runSaveError;
				}
				return runs.save(jobId, runId, outcome, finishedAt);
			}

			@Override
			public Optional<Instant> lastSuccess(String jobId) {
				duringRead.run();
				return runs.lastSuccess(jobId);
			}

			@Override
			public Optional<Instant> lastFailure(String jobId) {
				return runs.lastFailure(jobId);
			}

			@Override
			public int discardFutureFailures(String jobId, Instant now) {
				return runs.discardFutureFailures(jobId, now);
			}

			@Override
			public int discardFutureSuccesses(String jobId, Instant now) {
				return runs.discardFutureSuccesses(jobId, now);
			}
		};
		JobStateStore breakableStates = new JobStateStore() {
			@Override
			public Map<String, JobState> loadAll() {
				return states.loadAll();
			}

			@Override
			public void save(String jobId, JobState state) {
				if (saveFails) {
					throw new DataAccessResourceFailureException(SECRET, new SQLException(SECRET, "08006"));
				}
				states.save(jobId, state);
			}
		};
		task = arranque(job, breakableRuns, breakableStates, notifier);
		receiver = new RunReceiver(job, breakableRuns, task);
	}

	private void start() {
		start(DUMP);
		task.run();
	}

	private static String aviso(String jobId, UUID runId, RunOutcome first) {
		String results = first == SUCCESS
				? "Vale el primero: terminó bien. El segundo: falló."
				: "Vale el primero: falló. El segundo: terminó bien.";
		return "⚠️ " + jobId + ": la ejecución " + runId + " ha llegado con dos resultados. " + results;
	}

	private static String aviso(UUID runId) {
		return aviso(ID, runId, SUCCESS);
	}

	private void contradiction(UUID runId) {
		receiver.receive(runId, SUCCESS, clock.instant());
		receiver.receive(runId, FAIL, clock.instant());
	}

	/** Cada aviso entregado, aunque varios vayan en un mismo mensaje. */
	private List<String> lines() {
		return notifier.delivered.stream().flatMap(String::lines).toList();
	}

	private String storedOutcome(String jobId, UUID runId) {
		return new JdbcTemplate(database.owner()).queryForObject(
				"SELECT outcome FROM job_run WHERE job_id = ? AND run_id = ?", String.class, jobId, runId);
	}

	@ParameterizedTest
	@CsvSource(delimiter = '|', value = {
			"SUCCESS | FAIL | ⚠️ dump: la ejecución 11111111-2222-3333-4444-555555555555 ha llegado con dos "
					+ "resultados. Vale el primero: terminó bien. El segundo: falló.",
			"FAIL | SUCCESS | ⚠️ dump: la ejecución 11111111-2222-3333-4444-555555555555 ha llegado con dos "
					+ "resultados. Vale el primero: falló. El segundo: terminó bien."})
	void losDosOrdenesDanUnSoloAvisoYValeElPrimero(RunOutcome first, RunOutcome second, String text) {
		start(job("dump", "0 2 * * *", 2));
		task.run();

		assertThat(receiver.receive(RUN, first, clock.instant())).isEqualTo(SaveResult.NEW);
		assertThat(receiver.receive(RUN, second, clock.instant())).isEqualTo(SaveResult.REPEATED_DIFFERENT);
		// recibir no envía: eso lo hace la pasada del vigilante
		assertThat(notifier.attempts).isEmpty();
		task.run();
		task.run();

		assertThat(notifier.delivered).containsExactly(text);
		assertThat(storedOutcome("dump", RUN)).isEqualTo(first.name());
		assertThat(row("dump")).isEqualTo(new JobState(ServiceStatus.UP, null, null));
	}

	@Test
	void loNuevoYLoRepetidoIgualNoAvisan(CapturedOutput output) {
		start();

		assertThat(receiver.receive(RUN, SUCCESS, clock.instant())).isEqualTo(SaveResult.NEW);
		assertThat(receiver.receive(RUN, SUCCESS, clock.instant())).isEqualTo(SaveResult.REPEATED_SAME);
		assertThat(receiver.receive(OTHER, FAIL, clock.instant())).isEqualTo(SaveResult.NEW);
		assertThat(receiver.receive(OTHER, FAIL, clock.instant())).isEqualTo(SaveResult.REPEATED_SAME);
		task.run();

		assertThat(notifier.attempts).isEmpty();
		assertThat(output.getAll().lines().filter(line -> line.contains("WARN"))).isEmpty();
	}

	@Test
	void laMismaContradiccionAvisaUnaVezAntesYDespuesDeEnviarse() {
		start();
		contradiction(RUN);
		assertThat(receiver.receive(RUN, FAIL, clock.instant())).isEqualTo(SaveResult.REPEATED_DIFFERENT);
		notifier.failing = true;
		task.run();
		receiver.receive(RUN, FAIL, clock.instant());
		notifier.failing = false;
		task.run();
		assertThat(lines()).containsExactly(aviso(RUN));

		receiver.receive(RUN, FAIL, clock.instant());
		assertThat(receiver.receive(RUN, SUCCESS, clock.instant())).isEqualTo(SaveResult.REPEATED_SAME);
		task.run();
		task.run();

		assertThat(lines()).containsExactly(aviso(RUN));
	}

	@Test
	void dosEjecucionesDistintasDanDosAvisos() {
		start();

		contradiction(RUN);
		contradiction(OTHER);
		task.run();
		task.run();

		assertThat(lines()).containsExactlyInAnyOrder(aviso(RUN), aviso(OTHER));
	}

	@Test
	void unFalloSeguidoDeUnExitoCuentaComoFalloYAvisaUnaSolaVez() {
		start();
		go(at("2027-06-10T02:20:00+02:00"));
		receiver.receive(RUN, FAIL, clock.instant());
		receiver.receive(RUN, SUCCESS, clock.instant());
		task.run();

		assertThat(lines()).containsExactly(aviso(ID, RUN, FAIL), fallo("10/06/2027 02:20"));

		pasadaEn(task, "2027-06-10T04:00:00+02:00");

		assertThat(lines()).containsExactly(aviso(ID, RUN, FAIL), fallo("10/06/2027 02:20"));
		assertThat(row()).isEqualTo(down(null, null));
	}

	@Test
	void unFalloSeguidoDeUnExitoNoRecuperaAUnTrabajoCaido() {
		start();
		pasadaEn(task, "2027-06-10T04:00:00+02:00");
		go(at("2027-06-10T05:00:00+02:00"));

		receiver.receive(RUN, FAIL, clock.instant());
		receiver.receive(RUN, SUCCESS, clock.instant());
		task.run();
		task.run();

		assertThat(lines()).containsExactly(CAIDA, aviso(ID, RUN, FAIL));
		assertThat(row()).isEqualTo(down(null, null));
	}

	@Test
	void unExitoSeguidoDeUnFalloSigueContando() {
		start();
		go(at("2027-06-10T02:20:00+02:00"));
		contradiction(RUN);
		task.run();

		pasadaEn(task, "2027-06-10T04:00:00+02:00");
		assertThat(lines()).containsExactly(aviso(RUN));
		assertThat(row()).isEqualTo(new JobState(ServiceStatus.UP, null, null));

		pasadaEn(task, "2027-06-11T04:00:00+02:00");
		assertThat(lines()).containsExactly(aviso(RUN), caida("11/06/2027 04:00"));
	}

	@Test
	void conTelegramCaidoElAvisoSaleUnaVezCuandoVuelve() {
		start();
		notifier.failing = true;
		contradiction(RUN);
		task.run();
		task.run();
		assertThat(notifier.delivered).isEmpty();
		assertThat(row().pendingAlert()).isEqualTo(aviso(RUN));

		notifier.failing = false;
		task.run();
		task.run();

		assertThat(notifier.delivered).containsExactly(aviso(RUN));
		assertThat(row().pendingAlert()).isNull();
	}

	@Test
	void conLaBaseSinDejarGuardarElAvisoSaleIgualYNoSeRepiteAlVolver() {
		start();
		saveFails = true;
		contradiction(RUN);
		task.run();
		task.run();
		assertThat(notifier.delivered).containsExactly(aviso(RUN));

		saveFails = false;
		task.run();
		task.run();

		assertThat(notifier.delivered).containsExactly(aviso(RUN));
	}

	@Test
	void conLaBaseSinDejarLeerElAvisoSaleEnEsaPasada() {
		start();
		contradiction(RUN);
		duringRead = () -> {
			throw new DataAccessResourceFailureException(SECRET);
		};

		task.run();
		assertThat(notifier.delivered).containsExactly(aviso(RUN));
		task.run();

		assertThat(notifier.delivered).containsExactly(aviso(RUN));
	}

	@Test
	void conUnFalloInternoAlLeerElAvisoSaleIgual() {
		start();
		contradiction(RUN);
		duringRead = () -> {
			throw new IllegalStateException("fallo");
		};

		task.run();
		task.run();

		assertThat(lines()).containsExactlyInAnyOrder(aviso(RUN),
				"⚠️ " + ID + ": fallo interno de Vigía (IllegalStateException)");
	}

	@Test
	void elAvisoGuardadoComoPendienteSaleTrasReiniciar() {
		start();
		notifier.failing = true;
		contradiction(RUN);
		task.run();

		notifier.failing = false;
		start(DUMP);
		task.run();
		task.run();

		assertThat(notifier.delivered).containsExactly(aviso(RUN));
	}

	@Test
	void siGuardarLaEjecucionFallaNoHayAvisoYElReintentoFunciona() {
		start();
		receiver.receive(RUN, SUCCESS, clock.instant());
		RuntimeException error = new DataAccessResourceFailureException(SECRET);
		runSaveError = error;

		assertThatThrownBy(() -> receiver.receive(RUN, FAIL, clock.instant())).isSameAs(error);
		task.run();
		assertThat(notifier.attempts).isEmpty();

		runSaveError = null;
		assertThat(receiver.receive(RUN, FAIL, clock.instant())).isEqualTo(SaveResult.REPEATED_DIFFERENT);
		task.run();
		assertThat(notifier.delivered).containsExactly(aviso(RUN));
	}

	/** Caída enviada y guardada; llega un éxito y la base deja de guardar. */
	private void downWithSuccessAndNoSaving() {
		start();
		pasadaEn(task, "2027-06-10T04:00:00+02:00");
		successAt("2027-06-10T05:00:00+02:00");
		go(at("2027-06-10T05:00:00+02:00"));
		saveFails = true;
	}

	@Test
	void elAvisoNoArrastraUnaRecuperacionQueEsperaAGuardarse() {
		downWithSuccessAndNoSaving();
		task.run();

		contradiction(RUN);
		task.run();
		task.run();
		assertThat(lines()).containsExactly(CAIDA, aviso(RUN));

		saveFails = false;
		task.run();
		task.run();
		start(DUMP);
		task.run();

		assertThat(lines()).containsExactly(CAIDA, aviso(RUN), VERDE);
	}

	@Test
	void elAvisoYLaRecuperacionDeLaMismaPasadaSinGuardarTampocoVanJuntos() {
		downWithSuccessAndNoSaving();
		contradiction(RUN);

		task.run();
		task.run();
		assertThat(lines()).containsExactly(CAIDA, aviso(RUN));

		saveFails = false;
		task.run();
		task.run();
		assertThat(lines()).containsExactly(CAIDA, aviso(RUN), VERDE);
	}

	@Test
	void conTelegramYLecturaCaidosElAvisoNoLiberaLaRecuperacionEnEspera() {
		downWithSuccessAndNoSaving();
		task.run();
		contradiction(RUN);
		notifier.failing = true;
		duringRead = () -> {
			throw new DataAccessResourceFailureException(SECRET);
		};
		task.run();

		notifier.failing = false;
		task.run();
		task.run();
		assertThat(lines()).containsExactly(CAIDA, aviso(RUN));

		saveFails = false;
		duringRead = () -> {
		};
		task.run();
		task.run();
		assertThat(lines()).containsExactly(CAIDA, aviso(RUN), VERDE);
	}

	@Test
	void elAvisoYLaCaidaEnLaMismaPasadaSalenLosDos() {
		start();
		contradiction(RUN);

		pasadaEn(task, "2027-06-11T04:00:00+02:00");
		task.run();

		assertThat(lines()).containsExactlyInAnyOrder(aviso(RUN), CAIDA);
		assertThat(row()).isEqualTo(down(null, "2027-06-10T00:20:00+02:00"));
	}

	@Test
	void cadaContradiccionQuedaEnElLogConTrabajoYRunIdSinMensajesDeLaBase(CapturedOutput output) {
		start();
		saveFails = true;
		duringRead = () -> {
			throw new DataAccessResourceFailureException(SECRET, new SQLException(SECRET, "08006"));
		};

		contradiction(RUN);
		receiver.receive(RUN, FAIL, clock.instant());
		task.run();

		assertThat(output.getAll().lines().filter(line -> line.contains("WARN") && line.contains(RUN.toString())))
				.hasSize(2).allMatch(line -> line.contains(ID));
		assertThat(output.getAll()).doesNotContain("clave-secreta");
	}
}
