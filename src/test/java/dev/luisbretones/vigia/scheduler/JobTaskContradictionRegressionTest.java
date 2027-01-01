package dev.luisbretones.vigia.scheduler;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import dev.luisbretones.vigia.job.JobState;
import dev.luisbretones.vigia.job.JobStateStore;
import dev.luisbretones.vigia.job.RunOutcome;
import dev.luisbretones.vigia.job.RunStore;
import dev.luisbretones.vigia.job.SaveResult;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Fallos que encontró rompedor en el aviso de contradicciones. Están aquí y no
 * en regression porque JobTask solo se ve desde su paquete.
 */
class JobTaskContradictionRegressionTest extends JobTaskFixture {

	private static void report(JobTask task, int from, int until) {
		for (int n = from; n < until; n++) {
			task.reportContradiction(new UUID(7, n), RunOutcome.FAIL);
		}
	}

	private List<String> lines() {
		return notifier.delivered.stream().flatMap(String::lines).toList();
	}

	/** Un arranque cuya lectura del último éxito hace antes lo que se le diga. */
	private JobTask startReading(Runnable duringRead) {
		RunStore runs = runStore();
		return arranque(DUMP, new RunStore() {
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
		}, stateStore(), notifier);
	}

	@Test
	void muchasContradiccionesNoExpulsanUnaCaidaPendiente() {
		JobTask task = arranque();
		task.run();
		notifier.failing = true;
		report(task, 0, 1);
		task.run();
		pasadaEn(task, "2027-06-10T04:00:00+02:00");
		report(task, 1, 1000);
		task.run();

		notifier.failing = false;
		task.run();
		task.run();

		assertThat(lines()).containsOnlyOnce(caida("10/06/2027 04:00"));
		assertThat(row()).isEqualTo(down(null, null));
	}

	@Test
	void unaAvalanchaYaPendienteDejaSitioALaCaidaYALaRecuperacion() {
		JobTask task = arranque();
		task.run();
		notifier.failing = true;
		report(task, 0, 1000);
		task.run();
		pasadaEn(task, "2027-06-10T04:00:00+02:00");
		successAt("2027-06-10T05:00:00+02:00");
		pasadaEn(task, "2027-06-10T05:00:00+02:00");
		report(task, 1000, 2000);
		task.run();

		notifier.failing = false;
		task.run();
		task.run();

		assertThat(lines()).containsSubsequence(caida("10/06/2027 04:00"), recuperado("11/06/2027 04:00"));
	}

	@Test
	void variasAvalanchasConTelegramCaidoCuentanBienLosOmitidos() {
		JobTask task = arranque();
		task.run();
		notifier.failing = true;
		for (int i = 0; i < 3; i++) {
			report(task, i * 1000, (i + 1) * 1000);
			task.run();
		}

		notifier.failing = false;
		task.run();
		task.run();

		String all = String.join("\n", notifier.delivered);
		long shown = all.lines().filter(line -> line.startsWith("⚠️ ")).count();
		long omitted = Pattern.compile("avisos omitidos: (\\d+)").matcher(all).results()
				.mapToLong(match -> Long.parseLong(match.group(1))).sum();
		assertThat(shown + omitted).isEqualTo(3000);
	}

	@Test
	void siLaLecturaRevientaElAvisoYaEstaGuardadoParaElReinicio() {
		JobTask task = startReading(() -> {
			throw new IllegalStateException("fallo");
		});
		report(task, 0, 1);
		notifier.failing = true;
		task.run();

		notifier.failing = false;
		arranque().run();

		assertThat(lines()).hasSize(1).first().asString().startsWith("⚠️ " + ID + ": la ejecución ");
	}

	@Test
	void siVigiaSeParaDuranteLaLecturaElAvisoYaEstaGuardado() {
		JobTask task = startReading(() -> Thread.currentThread().interrupt());
		report(task, 0, 1);
		task.run();
		assertThat(Thread.interrupted()).isTrue();
		assertThat(notifier.attempts).isEmpty();

		arranque().run();

		assertThat(lines()).hasSize(1);
	}

	/** Sin el cerrojo, un aviso podría perderse entre los dos hilos. */
	@Test
	@Timeout(value = 60, unit = TimeUnit.SECONDS)
	void informarYRecogerUsanElMismoCerrojo() throws InterruptedException {
		JobTask task = arranque();
		task.run();

		assertThat(waitsFor(task, () -> report(task, 0, 1))).isTrue();
		assertThat(waitsFor(task, task::run)).isTrue();
	}

	/** Con el cerrojo cogido, una base colgada frenaría a quien recibe. */
	@Test
	void seGuardaFueraDelCerrojo() {
		JobStateStore states = stateStore();
		JobTask[] task = new JobTask[1];
		List<Boolean> held = new ArrayList<>();
		task[0] = arranque(DUMP, runStore(), new JobStateStore() {
			@Override
			public Map<String, JobState> loadAll() {
				return states.loadAll();
			}

			@Override
			public void save(String jobId, JobState state) {
				held.add(Thread.holdsLock(task[0]));
				states.save(jobId, state);
			}
		}, notifier);
		report(task[0], 0, 1);

		task[0].run();

		assertThat(held).isNotEmpty().containsOnly(false);
	}

	private static boolean waitsFor(Object lock, Runnable action) throws InterruptedException {
		Thread thread = new Thread(action);
		boolean waits;
		synchronized (lock) {
			thread.start();
			while (thread.getState() != Thread.State.BLOCKED && thread.isAlive()) {
				Thread.sleep(1);
			}
			waits = thread.isAlive();
		}
		thread.join();
		return waits;
	}
}
