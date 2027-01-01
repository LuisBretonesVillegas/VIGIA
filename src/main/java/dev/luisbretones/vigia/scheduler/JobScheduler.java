package dev.luisbretones.vigia.scheduler;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

import dev.luisbretones.vigia.alert.AlertNotifier;
import dev.luisbretones.vigia.job.JobDeadlineCheck;
import dev.luisbretones.vigia.job.JobDefinition;
import dev.luisbretones.vigia.job.JobState;
import dev.luisbretones.vigia.job.JobStateStore;
import dev.luisbretones.vigia.job.RetirementStore;
import dev.luisbretones.vigia.state.ServiceStatus;

/** Programa lo que vigila a los trabajos. */
public final class JobScheduler {

	private static final int INTERVAL_SECONDS = 60;

	private final AlertNotifier notifier;
	private final ScheduledExecutorService executor;
	private final LongSupplier nanoTime;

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
			tasks.put(job.id(), new JobTask(job, check, state, notifier, store));
		}
		// una sola pasada para todos: así una base caída da un aviso y no uno por
		// trabajo
		executor.scheduleWithFixedDelay(new JobRound(tasks, notifier, nanoTime), 0, INTERVAL_SECONDS, TimeUnit.SECONDS);
	}

	public void stop() {
		executor.shutdownNow();
	}
}
