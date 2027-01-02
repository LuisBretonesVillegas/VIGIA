package dev.luisbretones.vigia.scheduler;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DataAccessResourceFailureException;

import dev.luisbretones.vigia.alert.AlertNotifier;
import dev.luisbretones.vigia.check.CheckResult;
import dev.luisbretones.vigia.config.CheckDefinition;
import dev.luisbretones.vigia.config.CheckType;
import dev.luisbretones.vigia.job.JobDeadlineCheck;
import dev.luisbretones.vigia.job.JobDefinition;
import dev.luisbretones.vigia.job.JobSchedule;
import dev.luisbretones.vigia.job.JobState;
import dev.luisbretones.vigia.job.JobStateStore;
import dev.luisbretones.vigia.job.JobWatchStore;
import dev.luisbretones.vigia.job.RunOutcome;
import dev.luisbretones.vigia.job.RunStore;
import dev.luisbretones.vigia.job.SaveResult;
import dev.luisbretones.vigia.job.SizeLimit;
import dev.luisbretones.vigia.state.ServiceStateMachine;
import dev.luisbretones.vigia.state.ServiceStatus;
import dev.luisbretones.vigia.support.InMemoryStateStore;
import dev.luisbretones.vigia.support.MutableClock;
import dev.luisbretones.vigia.support.RecordingNotifier;

import static org.assertj.core.api.Assertions.assertThat;

/** Lo que se cuenta hacia fuera. Ante la duda, no se sabe. */
class HealthTest {

	private static final Instant NOW = Instant.parse("2027-06-10T00:20:00Z");
	private static final Duration AGE = Duration.ofMinutes(5);

	private final List<Health> whileSending = new ArrayList<>();
	private final InMemoryStateStore store = new InMemoryStateStore();
	private CheckResult result = CheckResult.failure(1, "500");
	private AlertingTask task;

	private Health health() {
		return task.lastHealth(System.nanoTime(), AGE);
	}

	private final AlertNotifier notifier = text -> whileSending.add(health());

	private void check(ServiceStatus saved, String pending) {
		task = new MonitorTask(new CheckDefinition("web", CheckType.HTTP, "https://ejemplo.com", 60, 1), () -> result,
				new ServiceStateMachine(1, saved), notifier, store, pending);
	}

	@Test
	void unaCaidaSeSabeAntesDeQueTelegramResponda() {
		check(ServiceStatus.UP, null);
		task.run();

		assertThat(whileSending).containsExactly(Health.DOWN);
		assertThat(health()).isEqualTo(Health.DOWN);
	}

	@Test
	void trasReiniciarNoSeSabeNadaHastaLaPrimeraPasada() {
		check(ServiceStatus.DOWN, "🔴 web pendiente");
		assertThat(health()).isEqualTo(Health.UNKNOWN);
		task.run();

		// la pendiente sale antes de mirar el servicio
		assertThat(whileSending).containsExactly(Health.UNKNOWN);
		assertThat(health()).isEqualTo(Health.DOWN);
	}

	@Test
	void unFalloInternoBorraLoQueSeSabia() {
		result = CheckResult.ok(1, "ok");
		check(ServiceStatus.UP, null);
		task.run();
		assertThat(health()).isEqualTo(Health.GOOD);

		AlertingTask broken = new AlertingTask("rota", new RecordingNotifier(), null) {
			private boolean fails;

			@Override
			void examine() {
				if (fails) {
					throw new IllegalStateException();
				}
				fails = true;
			}

			@Override
			Health health() {
				return Health.GOOD;
			}

			@Override
			void store(String pendingAlert) {
			}
		};
		task = broken;
		task.run();
		assertThat(health()).isEqualTo(Health.GOOD);
		task.run();
		assertThat(health()).isEqualTo(Health.UNKNOWN);
	}

	@Test
	void loVistoMientrasVigiaSeParaNoCuenta() {
		result = CheckResult.ok(1, "ok");
		check(ServiceStatus.UP, null);
		Thread.currentThread().interrupt();
		try {
			task.run();
			assertThat(health()).isEqualTo(Health.UNKNOWN);
		} finally {
			assertThat(Thread.interrupted()).isTrue();
		}
	}

	// --- trabajos leídos a medias ---

	private List<Long> sizes = List.of(100L, 100L, 100L, 100L, 100L, 100L);
	private DataAccessException sizesError;
	private DataAccessException startsError;
	private Instant success = NOW;
	private Instant since = NOW.minus(Duration.ofDays(30));

	private void job() {
		RunStore runs = new RunStore() {
			@Override
			public SaveResult save(String jobId, UUID runId, RunOutcome outcome, Instant finishedAt) {
				throw new AssertionError();
			}

			@Override
			public Optional<Instant> lastSuccess(String jobId) {
				return Optional.of(success);
			}

			@Override
			public Optional<Instant> lastFailure(String jobId) {
				return Optional.empty();
			}

			@Override
			public int discardFutureSuccesses(String jobId, Instant now) {
				return 0;
			}

			@Override
			public int discardFutureFailures(String jobId, Instant now) {
				return 0;
			}

			@Override
			public List<Long> sizes(String jobId, Instant from, Instant until) {
				if (sizesError != null) {
					throw sizesError;
				}
				return sizes;
			}

			@Override
			public Optional<Instant> openStart(String jobId, Instant since, Instant now) {
				if (startsError != null) {
					throw startsError;
				}
				return Optional.empty();
			}
		};
		JobWatchStore watches = new JobWatchStore() {
			@Override
			public Instant watchedSince(String jobId, Instant now) {
				return since;
			}

			@Override
			public void retireMissing(Collection<String> declaredIds) {
				throw new AssertionError();
			}
		};
		JobStateStore states = new JobStateStore() {
			@Override
			public Map<String, JobState> loadAll() {
				return Map.of();
			}

			@Override
			public void save(String jobId, JobState state) {
			}
		};
		JobDefinition dump = new JobDefinition("dump", JobSchedule.parse("0 2 * * *", Duration.ofHours(2)),
				Duration.ofHours(1), new SizeLimit(50, null));
		task = new JobTask(dump, new JobDeadlineCheck(runs, watches, new MutableClock(NOW, java.time.ZoneOffset.UTC)),
				new JobState(ServiceStatus.UP, null, null), notifier, states);
	}

	@Test
	void unTrabajoLeidoEnteroEstaBien() {
		job();
		task.run();

		assertThat(health()).isEqualTo(Health.GOOD);
	}

	@Test
	void unTrabajoRepuestoNoEstaBienPorUnaCopiaDeAntes() {
		// de hace diez minutos y aún en plazo, pero después pudo fallar
		success = NOW.minus(Duration.ofMinutes(10));
		since = NOW.minus(Duration.ofMinutes(1));
		job();
		task.run();

		assertThat(health()).isEqualTo(Health.UNKNOWN);
	}

	@Test
	void sinSaberSuTamanoOSiEstaAtascadoNoSePuedeDecirQueEstaBien() {
		sizesError = new DataAccessResourceFailureException("caída");
		job();
		task.run();
		assertThat(health()).isEqualTo(Health.UNKNOWN);

		sizesError = null;
		startsError = new DataAccessResourceFailureException("caída");
		task.run();
		assertThat(health()).isEqualTo(Health.UNKNOWN);
	}

	@Test
	void unaCopiaPequenaEsUnaCaidaAunqueNoSeSepaSiEstaAtascado() {
		sizes = List.of(100L, 100L, 100L, 100L, 100L, 1L);
		startsError = new DataAccessResourceFailureException("caída");
		job();
		task.run();

		assertThat(health()).isEqualTo(Health.DOWN);
	}
}
