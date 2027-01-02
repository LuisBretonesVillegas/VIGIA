package dev.luisbretones.vigia.scheduler;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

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
import dev.luisbretones.vigia.report.ReportStore;
import dev.luisbretones.vigia.state.ServiceStatus;

/** Programa lo que vigila a los trabajos. */
public final class JobScheduler {

	private static final int INTERVAL_SECONDS = 60;
	// cuánto pueden callar sin que se pare el latido
	private static final Duration MAX_SILENCE = Duration.ofMinutes(5);

	private final AlertNotifier notifier;
	private final ScheduledExecutorService executor;
	private final LongSupplier nanoTime;
	private final Map<JobDefinition, JobTask> watched = new HashMap<>();
	private JobRound round;
	private ScheduledExecutorService reports;
	private final List<Vital> vitals = new ArrayList<>();

	public JobScheduler(AlertNotifier notifier, ScheduledExecutorService executor) {
		this(notifier, executor, System::nanoTime);
	}

	JobScheduler(AlertNotifier notifier, ScheduledExecutorService executor, LongSupplier nanoTime) {
		this.notifier = notifier;
		this.executor = executor;
		this.nanoTime = nanoTime;
	}

	public void start(RetirementStore store) {
		executor.scheduleWithFixedDelay(vital(new RetirementTask(store, notifier)), 0, INTERVAL_SECONDS,
				TimeUnit.SECONDS);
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
		round = new JobRound(tasks, notifier, nanoTime);
		executor.scheduleWithFixedDelay(vital(round), 0, INTERVAL_SECONDS, TimeUnit.SECONDS);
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
		// apuntada antes de abrir: desde entonces las métricas leen la lista
		AlertingTask task = vital(new ApiTask(open, notifier));
		task.run();
		executor.scheduleWithFixedDelay(task, INTERVAL_SECONDS, INTERVAL_SECONDS, TimeUnit.SECONDS);
	}

	/**
	 * El informe semanal, en su propio hilo: si se cuelga, no frena ninguna alerta.
	 * Se llama después de watch().
	 */
	public void report(ReportStore store, Clock clock, ScheduledExecutorService own) {
		reports = own;
		List<String> ids = watched.keySet().stream().map(JobDefinition::id).sorted().toList();
		Supplier<Map<String, JobSummary>> summaries = round == null ? Map::of : round::summaries;
		own.scheduleWithFixedDelay(vital(new ReportTask(ids, summaries, store, clock, notifier)), 0, INTERVAL_SECONDS,
				TimeUnit.SECONDS);
	}

	public void stop() {
		executor.shutdownNow();
		if (reports != null) {
			reports.shutdownNow();
		}
	}

	/** Lo que tiene que seguir en marcha para que Vigía dé señales de vida. */
	List<Vital> vitals() {
		return List.copyOf(vitals);
	}

	/** Los trabajos, por orden alfabético. */
	List<Vital> jobs() {
		List<Vital> jobs = new ArrayList<>();
		watched.values().forEach(task -> jobs.add(new Vital(task, MAX_SILENCE)));
		jobs.sort(Comparator.comparing(job -> job.task().name()));
		return jobs;
	}

	/** Los que se leyeron en la última pasada; vacío si no ha habido ninguna. */
	Map<String, JobSummary> summaries() {
		Map<String, JobSummary> latest = round == null ? null : round.summaries();
		return latest == null ? Map.of() : latest;
	}

	private AlertingTask vital(AlertingTask task) {
		vitals.add(new Vital(task, MAX_SILENCE));
		return task;
	}
}
