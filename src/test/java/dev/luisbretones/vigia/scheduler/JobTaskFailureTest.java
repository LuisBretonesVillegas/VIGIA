package dev.luisbretones.vigia.scheduler;

import java.sql.SQLException;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.dao.DataAccessResourceFailureException;

import dev.luisbretones.vigia.job.JobState;
import dev.luisbretones.vigia.job.JobStateStore;
import dev.luisbretones.vigia.job.RunOutcome;
import dev.luisbretones.vigia.job.RunStore;
import dev.luisbretones.vigia.job.SaveResult;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

@ExtendWith(OutputCaptureExtension.class)
class JobTaskFailureTest extends JobTaskFixture {

	private static final String SECRET = "jdbc:postgresql://db/vigia?password=clave-secreta";

	private Runnable duringRead = () -> {
	};
	private Runnable duringSave = () -> {
	};
	private int saves;

	@AfterEach
	void quitarInterrupcion() {
		Thread.interrupted();
	}

	private static void databaseDown() {
		throw new DataAccessResourceFailureException(SECRET, new SQLException(SECRET, "08006"));
	}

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
				Optional<Instant> last = runs.lastSuccess(jobId);
				duringRead.run();
				return last;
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
				saves++;
				duringSave.run();
				states.save(jobId, state);
			}
		};
		return arranque(DUMP, breakableRuns, breakableStates, notifier);
	}

	private void run(JobTask task, String madrid) {
		go(at(madrid));
		assertThatCode(task::run).doesNotThrowAnyException();
	}

	@Test
	void conLaBaseCaidaNoHayAlertaNiCambioDeEstadoYNoSeFiltraElMensaje(CapturedOutput output) {
		JobTask task = task();
		task.run();
		duringRead = JobTaskFailureTest::databaseDown;

		run(task, "2027-06-10T04:00:00+02:00");
		run(task, "2027-06-10T05:00:00+02:00");

		assertThat(notifier.attempts).isEmpty();
		assertThat(saves).isZero();
		assertThat(output.getAll()).contains(ID).contains("DataAccessResourceFailureException (SQLState 08006)")
				.doesNotContain("clave-secreta");

		duringRead = () -> {
		};
		run(task, "2027-06-10T05:00:00+02:00");
		assertThat(notifier.delivered).containsExactly(caida("10/06/2027 04:00"));
	}

	@Test
	void conLaBaseCaidaUnCaidoSigueCaidoYLoPendienteSeSigueEnviando() {
		JobTask task = task();
		task.run();
		notifier.failing = true;
		run(task, "2027-06-10T04:00:00+02:00");
		successAt("2027-06-10T05:00:00+02:00");
		duringRead = JobTaskFailureTest::databaseDown;

		notifier.failing = false;
		run(task, "2027-06-10T05:00:00+02:00");

		assertThat(notifier.delivered).containsExactly(caida("10/06/2027 04:00"));
		assertThat(row()).isEqualTo(down(null, null));
	}

	@Test
	void siFallaElGuardadoLaAlertaSaleUnaVezYElEstadoSeGuardaDespues(CapturedOutput output) {
		JobTask task = task();
		task.run();
		duringSave = JobTaskFailureTest::databaseDown;

		run(task, "2027-06-10T04:00:00+02:00");
		run(task, "2027-06-10T05:00:00+02:00");
		run(task, "2027-06-10T06:00:00+02:00");
		assertThat(notifier.attempts).containsExactly(caida("10/06/2027 04:00"));
		assertThat(output.getAll()).doesNotContain("clave-secreta");

		duringSave = () -> {
		};
		run(task, "2027-06-10T07:00:00+02:00");
		assertThat(row()).isEqualTo(down(null, null));
		assertThat(notifier.attempts).hasSize(1);
	}

	@Test
	void siFallanElGuardadoYTelegramLaAlertaNoSePierde() {
		JobTask task = task();
		task.run();
		duringSave = JobTaskFailureTest::databaseDown;
		notifier.failing = true;
		run(task, "2027-06-10T04:00:00+02:00");

		notifier.failing = false;
		run(task, "2027-06-10T05:00:00+02:00");
		run(task, "2027-06-10T06:00:00+02:00");

		assertThat(notifier.delivered).containsExactly(caida("10/06/2027 04:00"));
	}

	@ParameterizedTest
	@ValueSource(classes = {IllegalStateException.class, StackOverflowError.class})
	void unaExcepcionOUnErrorDanUnSoloAvisoInternoYLaVigilanciaSigue(Class<? extends Throwable> type) {
		JobTask task = task();
		task.run();
		duringRead = () -> {
			if (type == StackOverflowError.class) {
				throw new StackOverflowError(SECRET);
			}
			throw new IllegalStateException(SECRET);
		};

		run(task, "2027-06-10T04:00:00+02:00");
		run(task, "2027-06-10T05:00:00+02:00");
		String aviso = "⚠️ " + ID + ": fallo interno de Vigía (" + type.getSimpleName() + ")";
		assertThat(notifier.attempts).containsExactly(aviso);

		duringRead = () -> {
		};
		run(task, "2027-06-10T06:00:00+02:00");
		assertThat(notifier.delivered).containsExactly(aviso, caida("10/06/2027 04:00"));
	}

	@Test
	void conVigiaParandoseNoCambiaElEstadoNiSeEnviaNada() {
		JobTask task = task();
		task.run();
		duringRead = () -> Thread.currentThread().interrupt();

		run(task, "2027-06-10T04:00:00+02:00");

		assertThat(Thread.interrupted()).isTrue();
		assertThat(notifier.attempts).isEmpty();
		assertThat(saves).isZero();

		duringRead = () -> {
		};
		run(task, "2027-06-10T05:00:00+02:00");
		assertThat(notifier.delivered).containsExactly(caida("10/06/2027 04:00"));
	}
}
