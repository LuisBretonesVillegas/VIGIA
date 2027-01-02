package dev.luisbretones.vigia.scheduler;

import java.time.Instant;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

import dev.luisbretones.vigia.alert.AlertNotifier;
import dev.luisbretones.vigia.api.CheckinReceiver;
import dev.luisbretones.vigia.job.JobDeadlineCheck;
import dev.luisbretones.vigia.job.JobDefinition;
import dev.luisbretones.vigia.job.JobState;
import dev.luisbretones.vigia.job.JobStateStore;
import dev.luisbretones.vigia.job.RetirementStore;
import dev.luisbretones.vigia.job.RunOutcome;
import dev.luisbretones.vigia.job.RunStore;
import dev.luisbretones.vigia.job.SaveResult;
import dev.luisbretones.vigia.state.ServiceStatus;

/** Programa lo que vigila a los trabajos. */
public final class JobScheduler {

	private static final int INTERVAL_SECONDS = 60;

	private final AlertNotifier notifier;
	private final ScheduledExecutorService executor;
	private final LongSupplier nanoTime;
	private final Map<JobDefinition, JobTask> watched = new HashMap<>();

	public JobScheduler(AlertNotifier notifier, ScheduledExecutorService executor) {
		this(notifier, executor, System::nanoTime);
	}

	JobScheduler(AlertNotifier notifier, ScheduledExecutorService executor, LongSupplier nanoTime) {
		this.notifier = notifier;
		this.executor = executor;
		this.nanoTime = nanoTime;
	}

	public void start(RetirementStore store) {
		executor.scheduleWithFixedDelay(new RetirementTask(store, notifier), 0, INTERVAL_SECONDS, TimeUnit.SECONDS);
	}

	/** Vigila los plazos de los trabajos declarados. */
	public void watch(List<JobDefinition> jobs, JobDeadlineCheck check, JobStateStore store,
			Map<String, JobState> saved) {
		if (jobs.isEmpty()) {
			return;
		}
		Map<String, JobTask> tasks = new LinkedHashMap<>();
		for (JobDefinition job : jobs) {
			JobState state = saved.getOrDefault(job.id(), new JobState(ServiceStatus.UP, null, null));
			JobTask task = new JobTask(job, check, state, notifier, store);
			tasks.put(job.id(), task);
			watched.put(job, task);
		}
		// una sola pasada para todos: así una base caída da un aviso y no uno por
		// trabajo
		executor.scheduleWithFixedDelay(new JobRound(tasks, notifier, nanoTime), 0, INTERVAL_SECONDS, TimeUnit.SECONDS);
	}

	/** Quien guarda los avisos de los trabajos. Se llama después de watch(). */
	public CheckinReceiver receiver(RunStore runs) {
		Map<String, RunReceiver> receivers = new HashMap<>();
		watched.forEach((job, task) -> receivers.put(job.id(), new RunReceiver(job, runs, task)));
		return new CheckinReceiver() {
			@Override
			public SaveResult receive(String jobId, UUID runId, RunOutcome outcome, Instant finishedAt) {
				return receive(jobId, runId, outcome, finishedAt, null);
			}

			@Override
			public SaveResult receive(String jobId, UUID runId, RunOutcome outcome, Instant finishedAt, Long bytes) {
				return receivers.get(jobId).receive(runId, outcome, finishedAt, bytes);
			}

			@Override
			public void start(String jobId, UUID runId) {
				runs.saveStart(jobId, runId);
			}
		};
	}

	/**
	 * Abre la API ya mismo y, si no puede, avisa y lo reintenta cada minuto. Con la
	 * API abierta, {@code open} no debe hacer nada.
	 */
	public void keepOpen(Runnable open) {
		ApiTask task = new ApiTask(open, notifier);
		task.run();
		executor.scheduleWithFixedDelay(task, INTERVAL_SECONDS, INTERVAL_SECONDS, TimeUnit.SECONDS);
	}

	public void stop() {
		executor.shutdownNow();
	}
}
