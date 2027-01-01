package dev.luisbretones.vigia.scheduler;

import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;

import dev.luisbretones.vigia.job.JobState;
import dev.luisbretones.vigia.job.JobStateStore;
import dev.luisbretones.vigia.job.RunOutcome;
import dev.luisbretones.vigia.job.RunStore;
import dev.luisbretones.vigia.job.SaveResult;
import dev.luisbretones.vigia.state.ServiceStatus;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Un 🟢 no sale hasta que se ha guardado, y mientras espera no retiene ninguna
 * caída. «La base caída» es que falle JobStateStore.save.
 */
class JobTaskUnsavedRecoveryTest extends JobTaskFixture {

	private static final String CAIDA = caida("10/06/2027 04:00");
	private static final String VERDE = recuperado("11/06/2027 04:00");
	private static final JobState LIMPIO_UP = new JobState(ServiceStatus.UP, null, null);

	private boolean saveFails;
	private Runnable duringRead = () -> {
	};

	/** La tarea real con almacenes que se pueden romper. */
	private JobTask task() {
		RunStore runs = runStore();
		JobStateStore states = stateStore();
		RunStore breakableRuns = new RunStore() {
			@Override
			public SaveResult save(String jobId, UUID runId, RunOutcome outcome, Instant finishedAt) {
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
					throw new DataAccessResourceFailureException("base caída");
				}
				states.save(jobId, state);
			}
		};
		return arranque(DUMP, breakableRuns, breakableStates, notifier);
	}

	/** Caída enviada y guardada; llega un éxito y la recuperación no se guarda. */
	private JobTask conRecuperacionEnEspera() {
		JobTask task = task();
		task.run();
		pasadaEn(task, "2027-06-10T04:00:00+02:00");
		successAt("2027-06-10T05:00:00+02:00");
		saveFails = true;
		pasadaEn(task, "2027-06-10T05:00:00+02:00");
		return task;
	}

	@Test
	void unaRecuperacionSinGuardarNoSeEnviaYTrasReiniciarEsElMismoIncidente() {
		JobTask task = conRecuperacionEnEspera();
		task.run();
		task.run();
		assertThat(notifier.attempts).containsExactly(CAIDA);

		// reinicio con el segundo plazo ya vencido
		saveFails = false;
		task = task();
		pasadaEn(task, "2027-06-11T04:00:00+02:00");
		task.run();
		assertThat(notifier.attempts).containsExactly(CAIDA);
		assertThat(row()).isEqualTo(down(null, null));

		successAt("2027-06-11T05:00:00+02:00");
		pasadaEn(task, "2027-06-11T05:00:00+02:00");
		assertThat(notifier.delivered).containsExactly(CAIDA, recuperado("12/06/2027 04:00"));
		assertThat(row()).isEqualTo(LIMPIO_UP);
	}

	@Test
	void alVolverLaBaseLaRecuperacionSaleUnaSolaVez() {
		JobTask task = conRecuperacionEnEspera();
		pasadaEn(task, "2027-06-10T06:00:00+02:00");
		task.run();
		assertThat(notifier.attempts).containsExactly(CAIDA);

		saveFails = false;
		pasadaEn(task, "2027-06-10T07:00:00+02:00");
		task.run();
		task.run();
		task().run();

		assertThat(notifier.attempts).containsExactly(CAIDA, VERDE);
		assertThat(notifier.delivered).containsExactly(CAIDA, VERDE);
		assertThat(row()).isEqualTo(LIMPIO_UP);
	}

	/** Caso A: la caída sigue sin enviar y la recuperación no se puede guardar. */
	private JobTask caidaSinEnviarYRecuperacionSinGuardar() {
		JobTask task = task();
		task.run();
		notifier.failing = true;
		pasadaEn(task, "2027-06-10T04:00:00+02:00");
		successAt("2027-06-10T05:00:00+02:00");
		saveFails = true;
		pasadaEn(task, "2027-06-10T05:00:00+02:00");
		task.run();
		assertThat(notifier.attempts).containsExactly(CAIDA, CAIDA, CAIDA);
		assertThat(notifier.delivered).isEmpty();

		notifier.failing = false;
		task.run();
		task.run();
		task.run();
		assertThat(notifier.attempts).containsExactly(CAIDA, CAIDA, CAIDA, CAIDA);
		assertThat(notifier.delivered).containsExactly(CAIDA);
		return task;
	}

	@Test
	void laRecuperacionEnEsperaNoRetieneLaCaidaAnterior() {
		JobTask task = caidaSinEnviarYRecuperacionSinGuardar();

		saveFails = false;
		task.run();
		task.run();

		assertThat(notifier.attempts).containsExactly(CAIDA, CAIDA, CAIDA, CAIDA, VERDE);
		assertThat(notifier.delivered).containsExactly(CAIDA, VERDE);
		assertThat(row()).isEqualTo(LIMPIO_UP);
	}

	@Test
	void laRecuperacionGuardadaConTelegramCaidoNoSePierdeAlReiniciar() {
		JobTask task = caidaSinEnviarYRecuperacionSinGuardar();
		notifier.failing = true;
		saveFails = false;
		task.run();
		assertThat(row()).isEqualTo(new JobState(ServiceStatus.UP, VERDE, null));

		notifier.failing = false;
		task().run();
		task().run();

		assertThat(notifier.delivered).containsExactly(CAIDA, VERDE);
		assertThat(row()).isEqualTo(LIMPIO_UP);
	}

	@Test
	void otraCaidaSacaLaRecuperacionEnEsperaDelanteEnUnSoloMensaje() {
		JobTask task = conRecuperacionEnEspera();
		assertThat(notifier.attempts).containsExactly(CAIDA);
		String juntos = VERDE + "\n" + caida("11/06/2027 04:00");

		pasadaEn(task, "2027-06-11T04:00:00+02:00");
		task.run();
		pasadaEn(task, "2027-06-11T05:00:00+02:00");
		assertThat(notifier.attempts).containsExactly(CAIDA, juntos);
		assertThat(notifier.delivered).containsExactly(CAIDA, juntos);

		saveFails = false;
		task.run();
		task.run();
		task().run();
		assertThat(notifier.attempts).containsExactly(CAIDA, juntos);
		assertThat(row()).isEqualTo(down(null, "2027-06-10T05:00:00+02:00"));
	}

	@Test
	void unaSegundaRecuperacionEnEsperaNoRetieneLoQueYaIbaConLaCaida() {
		JobTask task = conRecuperacionEnEspera();
		String juntos = VERDE + "\n" + caida("11/06/2027 04:00");
		notifier.failing = true;
		pasadaEn(task, "2027-06-11T04:00:00+02:00");
		successAt("2027-06-11T05:00:00+02:00");
		pasadaEn(task, "2027-06-11T05:00:00+02:00");
		assertThat(notifier.attempts).containsExactly(CAIDA, juntos, juntos);

		notifier.failing = false;
		task.run();
		task.run();
		assertThat(notifier.attempts).containsExactly(CAIDA, juntos, juntos, juntos);
		assertThat(notifier.delivered).containsExactly(CAIDA, juntos);

		saveFails = false;
		task.run();
		task.run();
		assertThat(notifier.delivered).containsExactly(CAIDA, juntos, recuperado("12/06/2027 04:00"));
		assertThat(row()).isEqualTo(LIMPIO_UP);
	}

	@Test
	void sinPoderLeerNiGuardarLaRecuperacionSigueEsperando() {
		JobTask task = conRecuperacionEnEspera();
		duringRead = () -> {
			throw new DataAccessResourceFailureException("base caída");
		};
		pasadaEn(task, "2027-06-10T06:00:00+02:00");
		task.run();
		assertThat(notifier.attempts).containsExactly(CAIDA);

		duringRead = () -> {
		};
		saveFails = false;
		task.run();
		task.run();

		assertThat(notifier.delivered).containsExactly(CAIDA, VERDE);
		assertThat(row()).isEqualTo(LIMPIO_UP);
	}

	@Test
	void unFalloInternoNoSacaLaRecuperacionSinGuardar() {
		JobTask task = conRecuperacionEnEspera();
		duringRead = () -> {
			throw new IllegalStateException("fallo");
		};
		String interno = "⚠️ " + ID + ": fallo interno de Vigía (IllegalStateException)";
		pasadaEn(task, "2027-06-10T06:00:00+02:00");
		task.run();
		assertThat(notifier.attempts).containsExactly(CAIDA, interno);

		duringRead = () -> {
		};
		saveFails = false;
		task.run();
		task.run();

		assertThat(notifier.delivered).containsExactly(CAIDA, interno, VERDE);
		assertThat(row()).isEqualTo(LIMPIO_UP);
	}

	@Test
	void trasUnFalloInternoSeReintentaGuardarLaRecuperacion() {
		JobTask task = conRecuperacionEnEspera();
		duringRead = () -> {
			throw new IllegalStateException("fallo");
		};
		saveFails = false;
		pasadaEn(task, "2027-06-10T06:00:00+02:00");
		task.run();

		assertThat(notifier.delivered).containsExactly(CAIDA, VERDE,
				"⚠️ " + ID + ": fallo interno de Vigía (IllegalStateException)");
		assertThat(row()).isEqualTo(LIMPIO_UP);
	}

	@Test
	void trasUnFalloInternoYUnReinicioLaSegundaCaidaAvisa() {
		JobTask task = conRecuperacionEnEspera();
		duringRead = () -> {
			throw new IllegalStateException("fallo");
		};
		saveFails = false;
		pasadaEn(task, "2027-06-10T06:00:00+02:00");
		duringRead = () -> {
		};

		task = task();
		pasadaEn(task, "2027-06-11T04:00:00+02:00");
		task.run();

		assertThat(notifier.delivered).containsExactly(CAIDA, VERDE,
				"⚠️ " + ID + ": fallo interno de Vigía (IllegalStateException)", caida("11/06/2027 04:00"));
		assertThat(row()).isEqualTo(down(null, "2027-06-10T05:00:00+02:00"));
	}
}
