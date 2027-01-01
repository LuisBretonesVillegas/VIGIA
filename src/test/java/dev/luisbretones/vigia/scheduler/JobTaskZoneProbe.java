package dev.luisbretones.vigia.scheduler;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Collection;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import dev.luisbretones.vigia.job.JobDeadlineCheck;
import dev.luisbretones.vigia.job.JobState;
import dev.luisbretones.vigia.job.JobStateStore;
import dev.luisbretones.vigia.job.JobWatchStore;
import dev.luisbretones.vigia.job.RunOutcome;
import dev.luisbretones.vigia.job.RunStore;
import dev.luisbretones.vigia.job.SaveResult;
import dev.luisbretones.vigia.state.ServiceStatus;

/**
 * Se ejecuta en una JVM aparte, con la zona que le pongan: imprime la zona y la
 * alerta de un trabajo vencido. Todo en memoria.
 */
public final class JobTaskZoneProbe {

	static final String ZONE = "ZONA=";
	static final String ALERT = "ALERTA=";

	private JobTaskZoneProbe() {
	}

	public static void main(String[] args) {
		System.out.println(ZONE + ZoneId.systemDefault());
		RunStore runs = new RunStore() {
			@Override
			public SaveResult save(String jobId, UUID runId, RunOutcome outcome, Instant finishedAt) {
				throw new UnsupportedOperationException();
			}

			@Override
			public Optional<Instant> lastSuccess(String jobId) {
				return Optional.empty();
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
				return JobTaskFixture.VISTO;
			}

			@Override
			public void retireMissing(Collection<String> declaredIds) {
				throw new UnsupportedOperationException();
			}
		};
		JobStateStore states = new JobStateStore() {
			@Override
			public Map<String, JobState> loadAll() {
				return Map.of();
			}

			@Override
			public void save(String jobId, JobState state) {
				// no hace falta recordar nada: es una sola pasada
			}
		};
		Clock clock = Clock.fixed(JobTaskFixture.PLAZO, ZoneOffset.UTC);
		new JobTask(JobTaskFixture.DUMP, new JobDeadlineCheck(runs, watches, clock),
				new JobState(ServiceStatus.UP, null, null), message -> System.out.println(ALERT + message), states)
				.run();
	}
}
