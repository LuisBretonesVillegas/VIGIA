package dev.luisbretones.vigia.scheduler;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.dao.DataAccessResourceFailureException;

import dev.luisbretones.vigia.check.CheckResult;
import dev.luisbretones.vigia.config.CheckDefinition;
import dev.luisbretones.vigia.config.CheckType;
import dev.luisbretones.vigia.state.ServiceStateMachine;
import dev.luisbretones.vigia.state.ServiceStatus;
import dev.luisbretones.vigia.support.InMemoryStateStore;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

/** Solo late si Vigía está vigilando de verdad. */
@ExtendWith(OutputCaptureExtension.class)
class HeartbeatTaskTest extends JobRoundFixture {

	private static final Duration MINUTE = Duration.ofMinutes(1);

	private final List<AlertingTask> tasks = new ArrayList<>();
	private final List<AlertingTask> stuck = new ArrayList<>();
	private final AtomicInteger beats = new AtomicInteger();
	private RuntimeException beatFailure;
	private RuntimeException databaseFailure;
	private RuntimeException apiFailure;
	private CheckResult result = CheckResult.ok(1, "ok");

	private final MonitorTask web = new MonitorTask(
			new CheckDefinition("web", CheckType.HTTP, "https://ejemplo.com", 60, 1), () -> result,
			new ServiceStateMachine(1), notifier, new InMemoryStateStore(), null);
	private final DatabaseTask database = new DatabaseTask(() -> fail(databaseFailure), notifier);
	private final ApiTask api = new ApiTask(() -> fail(apiFailure), notifier);
	private final JobRound jobs = round("a", "b");

	private static void fail(RuntimeException failure) {
		if (failure != null) {
			throw failure;
		}
	}

	private HeartbeatTask heartbeat(AlertingTask... watched) {
		List<Vital> vitals = new ArrayList<>();
		for (AlertingTask task : watched) {
			tasks.add(task);
			vitals.add(new Vital(task, Duration.ofMinutes(5)));
		}
		return new HeartbeatTask(vitals, () -> {
			fail(beatFailure);
			beats.incrementAndGet();
		}, nanos::get);
	}

	/** Cada minuto pasan las tareas que no estén atascadas y luego el latido. */
	private int beatsIn(HeartbeatTask heartbeat, int minutes) {
		int before = beats.get();
		for (int i = 0; i < minutes; i++) {
			elapse(MINUTE);
			tasks.stream().filter(task -> !stuck.contains(task)).forEach(Runnable::run);
			heartbeat.run();
		}
		return beats.get() - before;
	}

	private HeartbeatTask beating(AlertingTask... watched) {
		HeartbeatTask heartbeat = heartbeat(watched);
		beatsIn(heartbeat, 5);
		assertThat(beatsIn(heartbeat, 3)).as("late con todo en marcha").isEqualTo(3);
		return heartbeat;
	}

	@Test
	void noLateHastaLlevarTresMinutosEnMarcha() {
		HeartbeatTask heartbeat = heartbeat(web);

		assertThat(beatsIn(heartbeat, 2)).isZero();
		assertThat(beatsIn(heartbeat, 1)).isEqualTo(1);
	}

	@Test
	void noLateSiUnaTareaNuncaHaTerminadoUnaPasada() {
		HeartbeatTask heartbeat = heartbeat(web, database);
		stuck.add(web);

		assertThat(beatsIn(heartbeat, 5)).isZero();
	}

	@Test
	void unServicioCaidoNoParaElLatido() {
		HeartbeatTask heartbeat = beating(web);
		result = CheckResult.failure(1, "caído");

		assertThat(beatsIn(heartbeat, 60)).isEqualTo(60);
	}

	@Test
	void unaTareaAtascadaLoParaPasadoSuMargenYAlVolverLate() {
		HeartbeatTask heartbeat = beating(web, database);
		stuck.add(web);

		assertThat(beatsIn(heartbeat, 5)).isEqualTo(5);
		assertThat(beatsIn(heartbeat, 10)).isZero();

		stuck.clear();
		assertThat(beatsIn(heartbeat, 2)).isEqualTo(2);
	}

	@Test
	void unaPasadaConFalloInternoNoCuenta() {
		AlertingTask broken = new AlertingTask("rota", notifier, null) {
			@Override
			void examine() {
				throw new NoClassDefFoundError("simulado");
			}

			@Override
			void store(String pendingAlert) {
			}
		};

		assertThat(beatsIn(heartbeat(web, broken), 10)).isZero();
	}

	@Test
	void conLaBaseCaidaNoLate() {
		HeartbeatTask heartbeat = beating(database);
		databaseFailure = new IllegalStateException("caída");
		beatsIn(heartbeat, 5);

		assertThat(beatsIn(heartbeat, 5)).isZero();
	}

	@Test
	void conLaApiCerradaNoLate() {
		HeartbeatTask heartbeat = beating(api);
		apiFailure = new IllegalStateException("puerto ocupado");
		beatsIn(heartbeat, 5);

		assertThat(beatsIn(heartbeat, 5)).isZero();
	}

	@Test
	void siUnSoloTrabajoNoSePuedeLeerNoLate() {
		HeartbeatTask heartbeat = beating(jobs);
		reads.put("b", () -> {
			throw new DataAccessResourceFailureException("caída");
		});
		beatsIn(heartbeat, 5);

		assertThat(beatsIn(heartbeat, 5)).isZero();
	}

	@Test
	void unAvisoSinEntregarTreintaMinutosLoParaYAlEntregarseLate() {
		HeartbeatTask heartbeat = beating(web);
		notifier.failing = true;
		result = CheckResult.failure(1, "caído");

		assertThat(beatsIn(heartbeat, 31)).isEqualTo(31);
		assertThat(beatsIn(heartbeat, 10)).isZero();

		notifier.failing = false;
		assertThat(beatsIn(heartbeat, 2)).isEqualTo(2);
	}

	@Test
	void tambienElAvisoDeUnTrabajo() {
		HeartbeatTask heartbeat = beating(jobs);
		notifier.failing = true;
		overdue.put("a", true);
		beatsIn(heartbeat, 31);

		assertThat(beatsIn(heartbeat, 5)).isZero();
	}

	@Test
	void tambienUnaRecuperacionQueEsperaAGuardarse() {
		InMemoryStateStore store = new InMemoryStateStore();
		MonitorTask unsaved = new MonitorTask(new CheckDefinition("web", CheckType.HTTP, "https://ejemplo.com", 60, 1),
				() -> result, new ServiceStateMachine(1, ServiceStatus.DOWN), notifier, store, null);
		store.failing = true;
		HeartbeatTask heartbeat = heartbeat(unsaved);
		beatsIn(heartbeat, 31);

		assertThat(beatsIn(heartbeat, 5)).isZero();

		store.failing = false;
		assertThat(beatsIn(heartbeat, 2)).isEqualTo(2);
	}

	@Test
	void unLatidoQueFallaNoMataLaTareaYElLogLoDiceUnaVez(CapturedOutput output) {
		HeartbeatTask heartbeat = beating(web);
		beatFailure = new IllegalStateException("el servicio respondió HTTP 500");
		beatsIn(heartbeat, 5);

		assertThat(output.getAll()).containsOnlyOnce("HTTP 500");

		beatFailure = null;
		assertThat(beatsIn(heartbeat, 2)).isEqualTo(2);
	}

	@Test
	void elLogDicePorQueNoLateSinRepetirlo(CapturedOutput output) {
		HeartbeatTask heartbeat = beating(web);
		stuck.add(web);
		beatsIn(heartbeat, 20);

		assertThat(output.getAll().lines().filter(line -> line.contains("latido") && line.contains("'web'")))
				.hasSize(1);
	}

	@Test
	void unFalloAjenoDelEnvioNoEnsenaSuMensaje(CapturedOutput output) {
		HeartbeatTask heartbeat = beating(web);
		beatFailure = new IllegalArgumentException("https://secreto.example");
		beatsIn(heartbeat, 2);

		assertThat(output.getAll()).contains("IllegalArgumentException").doesNotContain("secreto.example");
	}

	@Test
	void seVigilanTodasLasTareasConSuMargen() {
		ScheduledExecutorService executor = mock(ScheduledExecutorService.class);
		CheckScheduler checks = new CheckScheduler(notifier, new InMemoryStateStore(), executor);
		checks.start(List.of(new CheckDefinition("web", CheckType.HTTP, "https://ejemplo.com", 3600, 1)), Map.of());
		checks.watchDatabase(() -> {
		}, executor);
		JobScheduler scheduler = new JobScheduler(notifier, executor);
		scheduler.start(null);
		scheduler.watch(List.of(job("a")), check(), states, Map.of());
		scheduler.report(null, clock, executor);
		scheduler.keepOpen(() -> {
		});

		assertThat(checks.vitals()).extracting(Vital::maxSilence).containsExactly(Duration.ofMinutes(65),
				Duration.ofMinutes(2));
		assertThat(checks.vitals()).extracting(vital -> (Object) vital.task().getClass())
				.containsExactly(MonitorTask.class, DatabaseTask.class);
		assertThat(scheduler.vitals()).extracting(Vital::maxSilence).containsOnly(Duration.ofMinutes(5));
		assertThat(scheduler.vitals()).extracting(vital -> (Object) vital.task().getClass())
				.containsExactly(RetirementTask.class, JobRound.class, ReportTask.class, ApiTask.class);
	}
}
