package dev.luisbretones.vigia.scheduler;

import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

import dev.luisbretones.vigia.job.JobDeadlineCheck;
import dev.luisbretones.vigia.job.JobDefinition;
import dev.luisbretones.vigia.job.JobSchedule;
import dev.luisbretones.vigia.job.JobState;
import dev.luisbretones.vigia.job.JobStateStore;
import dev.luisbretones.vigia.job.JobWatchStore;
import dev.luisbretones.vigia.job.RunOutcome;
import dev.luisbretones.vigia.job.RunStore;
import dev.luisbretones.vigia.job.SaveResult;
import dev.luisbretones.vigia.state.ServiceStatus;
import dev.luisbretones.vigia.support.MutableClock;
import dev.luisbretones.vigia.support.RecordingNotifier;

/** Almacenes falsos en memoria y un tiempo monótono que mueve el test. */
abstract class JobRoundFixture {

	static final Instant NOW = Instant.parse("2027-06-10T00:20:00Z");
	static final Instant LONG_AGO = Instant.parse("2001-06-10T00:20:00Z");

	final RecordingNotifier notifier = new RecordingNotifier();
	final MutableClock clock = new MutableClock(NOW, ZoneOffset.UTC);
	final AtomicLong nanos = new AtomicLong();
	/** Lo que pasa al leer cada trabajo: fallar, tardar, interrumpir. */
	final Map<String, Runnable> reads = new ConcurrentHashMap<>();
	/** Los que están vencidos. */
	final Map<String, Boolean> overdue = new ConcurrentHashMap<>();
	/** El último éxito de los que no están vencidos, si lo hay. */
	final Map<String, Instant> successes = new ConcurrentHashMap<>();
	final Map<String, Integer> readCount = new ConcurrentHashMap<>();
	final Map<String, JobState> rows = new ConcurrentHashMap<>();

	final JobStateStore states = new JobStateStore() {
		@Override
		public Map<String, JobState> loadAll() {
			return new HashMap<>(rows);
		}

		@Override
		public void save(String jobId, JobState state) {
			rows.put(jobId, state);
		}
	};

	JobDeadlineCheck check() {
		RunStore runs = new RunStore() {
			@Override
			public SaveResult save(String jobId, UUID runId, RunOutcome outcome, Instant finishedAt) {
				throw new AssertionError("la pasada no guarda ejecuciones");
			}

			@Override
			public Optional<Instant> lastSuccess(String jobId) {
				readCount.merge(jobId, 1, Integer::sum);
				reads.getOrDefault(jobId, () -> {
				}).run();
				return overdue.getOrDefault(jobId, false)
						? Optional.empty()
						: Optional.ofNullable(successes.get(jobId));
			}

			@Override
			public Optional<Instant> lastFailure(String jobId) {
				return Optional.empty();
			}

			@Override
			public int discardFutureFailures(String jobId, Instant now) {
				return 0;
			}

			@Override
			public int discardFutureSuccesses(String jobId, Instant now) {
				return 0;
			}
		};
		JobWatchStore watches = new JobWatchStore() {
			@Override
			public Instant watchedSince(String jobId, Instant now) {
				return overdue.getOrDefault(jobId, false) || successes.containsKey(jobId) ? LONG_AGO : now;
			}

			@Override
			public void retireMissing(java.util.Collection<String> declaredIds) {
				throw new AssertionError("la pasada no retira trabajos");
			}
		};
		return new JobDeadlineCheck(runs, watches, clock);
	}

	static JobDefinition job(String id) {
		return new JobDefinition(id, JobSchedule.parse("0 2 * * *", Duration.ofHours(2)));
	}

	JobTask task(String id) {
		return new JobTask(job(id), check(), new JobState(ServiceStatus.UP, null, null), notifier, states);
	}

	JobRound round(List<String> ids) {
		Map<String, JobTask> tasks = new TreeMap<>();
		ids.forEach(id -> tasks.put(id, task(id)));
		return new JobRound(tasks, notifier, nanos::get);
	}

	JobRound round(String... ids) {
		return round(List.of(ids));
	}

	void elapse(Duration duration) {
		nanos.addAndGet(duration.toNanos());
	}

	void pass(JobRound round, Duration after) {
		elapse(after);
		round.run();
	}
}
