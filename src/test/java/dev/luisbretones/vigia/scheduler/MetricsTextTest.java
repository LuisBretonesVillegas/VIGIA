package dev.luisbretones.vigia.scheduler;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ScheduledExecutorService;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.dao.DataAccessResourceFailureException;

import dev.luisbretones.vigia.alert.AlertException;
import dev.luisbretones.vigia.alert.AlertNotifier;
import dev.luisbretones.vigia.check.CheckResult;
import dev.luisbretones.vigia.config.CheckDefinition;
import dev.luisbretones.vigia.config.CheckType;
import dev.luisbretones.vigia.job.JobDefinition;
import dev.luisbretones.vigia.support.InMemoryStateStore;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.atLeast;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

/** Las métricas dicen lo que Vigía sabe, y "no se sabe" nunca parece "bien". */
class MetricsTextTest extends JobRoundFixture {

	private final InMemoryStateStore checkStates = new InMemoryStateStore();
	private final Map<String, CheckResult> results = new HashMap<>();
	private RuntimeException databaseFailure;
	private RuntimeException telegramFailure;
	private final AlertNotifier telegram = text -> {
		if (telegramFailure != null) {
			throw telegramFailure;
		}
		notifier.send(text);
	};
	private final List<Runnable> tasks = new ArrayList<>();
	private Duration later = Duration.ZERO;

	private MetricsText metrics(List<String> checks, List<String> jobs) {
		ScheduledExecutorService executor = mock(ScheduledExecutorService.class);
		CheckScheduler checkScheduler = new CheckScheduler(telegram, checkStates, executor,
				definition -> () -> results.getOrDefault(definition.name(), CheckResult.ok(1, "ok")));
		checkScheduler.start(checks.stream()
				.map(name -> new CheckDefinition(name, CheckType.HTTP, "https://ejemplo.com", 60, 2)).toList(),
				Map.of());
		checkScheduler.watchDatabase(() -> {
			if (databaseFailure != null) {
				throw databaseFailure;
			}
		}, executor);
		JobScheduler jobScheduler = new JobScheduler(telegram, executor);
		List<JobDefinition> definitions = jobs.stream().map(JobRoundFixture::job).toList();
		jobScheduler.watch(definitions, check(), states, Map.of());
		ArgumentCaptor<Runnable> scheduled = ArgumentCaptor.forClass(Runnable.class);
		verify(executor, atLeast(1)).scheduleWithFixedDelay(scheduled.capture(), anyLong(), anyLong(), any());
		tasks.addAll(scheduled.getAllValues());
		return new MetricsText(checkScheduler, jobScheduler, () -> System.nanoTime() + later.toNanos());
	}

	private void pass() {
		tasks.forEach(Runnable::run);
	}

	private static List<String> samples(MetricsText metrics) {
		return metrics.get().lines().filter(line -> !line.startsWith("#")).toList();
	}

	@Test
	void elTextoEnteroConTodoBien() {
		successes.put("dump", clock.instant());
		MetricsText metrics = metrics(List.of("web"), List.of("dump"));
		pass();

		// se empieza a vigilar el 10 a las 02:20 de Madrid: el plazo es el 11 a las
		// 04:00
		assertThat(metrics.get()).isEqualTo(
				"""
						# HELP vigia_check_state Check: 1 bien, 0 caído, -1 no se sabe.
						# TYPE vigia_check_state gauge
						vigia_check_state{vigia_check="web"} 1
						# HELP vigia_check_seconds_since_good_pass Segundos desde la última pasada terminada.
						# TYPE vigia_check_seconds_since_good_pass gauge
						vigia_check_seconds_since_good_pass{vigia_check="web"} 0
						# HELP vigia_job_state Trabajo: 1 bien, 0 caído, -1 no se sabe.
						# TYPE vigia_job_state gauge
						vigia_job_state{vigia_job="dump"} 1
						# HELP vigia_job_last_success_timestamp_seconds Último éxito. Falta si no hay o no se sabe.
						# TYPE vigia_job_last_success_timestamp_seconds gauge
						vigia_job_last_success_timestamp_seconds{vigia_job="dump"} 1812586800
						# HELP vigia_job_deadline_timestamp_seconds Plazo del trabajo. Falta si no se sabe.
						# TYPE vigia_job_deadline_timestamp_seconds gauge
						vigia_job_deadline_timestamp_seconds{vigia_job="dump"} 1812679200
						# HELP vigia_database_state Base de datos: 1 responde, 0 no responde, -1 no se sabe.
						# TYPE vigia_database_state gauge
						vigia_database_state 1
						# HELP vigia_task_seconds_since_good_pass Segundos desde la última pasada buena. +Inf si no ha habido.
						# TYPE vigia_task_seconds_since_good_pass gauge
						vigia_task_seconds_since_good_pass{vigia_task="base de datos"} 0
						vigia_task_seconds_since_good_pass{vigia_task="trabajos sin comprobar"} 0
						# HELP vigia_tasks_with_undelivered_alerts Tareas con avisos sin entregar. Los trabajos cuentan como una.
						# TYPE vigia_tasks_with_undelivered_alerts gauge
						vigia_tasks_with_undelivered_alerts 0
						""");
	}

	@Test
	void antesDeLaPrimeraPasadaNadaEstaBien() {
		assertThat(samples(metrics(List.of("web"), List.of("dump")))).containsExactly(
				"vigia_check_state{vigia_check=\"web\"} -1",
				"vigia_check_seconds_since_good_pass{vigia_check=\"web\"} +Inf",
				"vigia_job_state{vigia_job=\"dump\"} -1", "vigia_database_state -1",
				"vigia_task_seconds_since_good_pass{vigia_task=\"base de datos\"} +Inf",
				"vigia_task_seconds_since_good_pass{vigia_task=\"trabajos sin comprobar\"} +Inf",
				"vigia_tasks_with_undelivered_alerts 0");
	}

	@Test
	void unCheckPasaPorNoSeSabeAntesDeCaer() {
		MetricsText metrics = metrics(List.of("web"), List.of());
		results.put("web", CheckResult.failure(1, "500"));
		pass();
		assertThat(samples(metrics)).contains("vigia_check_state{vigia_check=\"web\"} -1");
		pass();
		assertThat(samples(metrics)).contains("vigia_check_state{vigia_check=\"web\"} 0");
		results.clear();
		pass();
		assertThat(samples(metrics)).contains("vigia_check_state{vigia_check=\"web\"} 1");
	}

	@Test
	void unaRecuperacionSinGuardarNoEstaBien() {
		MetricsText metrics = metrics(List.of("web"), List.of());
		results.put("web", CheckResult.failure(1, "500"));
		pass();
		pass();
		results.clear();
		checkStates.failing = true;
		pass();
		assertThat(samples(metrics)).contains("vigia_check_state{vigia_check=\"web\"} -1",
				"vigia_tasks_with_undelivered_alerts 1");

		checkStates.failing = false;
		pass();
		assertThat(samples(metrics)).contains("vigia_check_state{vigia_check=\"web\"} 1");
	}

	@Test
	void unTrabajoQueNoSePuedeLeerNoTieneEstadoNiPlazo() {
		successes.put("fotos", clock.instant());
		MetricsText metrics = metrics(List.of("web"), List.of("dump", "fotos"));
		pass();
		reads.put("dump", () -> {
			throw new DataAccessResourceFailureException("caída");
		});
		pass();

		assertThat(samples(metrics))
				.contains("vigia_job_state{vigia_job=\"dump\"} -1", "vigia_job_state{vigia_job=\"fotos\"} 1")
				.filteredOn(line -> line.contains("deadline")).singleElement().asString().contains("fotos");
	}

	@Test
	void unTrabajoQueNuncaHaTerminadoBienNoSeSabe() {
		MetricsText metrics = metrics(List.of("web"), List.of("dump"));
		pass();

		assertThat(samples(metrics)).contains("vigia_job_state{vigia_job=\"dump\"} -1")
				.anyMatch(line -> line.startsWith("vigia_job_deadline_timestamp_seconds{vigia_job=\"dump\"}"));
	}

	@Test
	void unTrabajoVencidoEstaCaido() {
		MetricsText metrics = metrics(List.of("web"), List.of("dump"));
		overdue.put("dump", true);
		pass();

		assertThat(samples(metrics)).contains("vigia_job_state{vigia_job=\"dump\"} 0");
	}

	@Test
	void laBaseCaidaSeVe() {
		MetricsText metrics = metrics(List.of("web"), List.of());
		databaseFailure = new DataAccessResourceFailureException("caída");
		pass();

		assertThat(samples(metrics)).contains("vigia_database_state 0");
	}

	@Test
	void unEstadoViejoDejaDeSaberse() {
		MetricsText metrics = metrics(List.of("web"), List.of("dump"));
		pass();
		later = Duration.ofMinutes(7);

		assertThat(samples(metrics)).contains("vigia_check_state{vigia_check=\"web\"} -1",
				"vigia_job_state{vigia_job=\"dump\"} -1", "vigia_database_state -1",
				"vigia_check_seconds_since_good_pass{vigia_check=\"web\"} 420");
	}

	@Test
	void seCuentanLasTareasConAvisosSinEntregar() {
		MetricsText metrics = metrics(List.of("web", "otra"), List.of("dump"));
		telegramFailure = new AlertException("Telegram respondió HTTP 500");
		results.put("web", CheckResult.failure(1, "500"));
		overdue.put("dump", true);
		pass();
		pass();

		assertThat(samples(metrics)).contains("vigia_tasks_with_undelivered_alerts 2");
	}

	@Test
	void unNombreRaroNoRompeElFormatoNiRepiteUnaSerie() {
		MetricsText metrics = metrics(List.of("a\"} 1\\n", "base de datos"), List.of());
		pass();

		List<String> samples = samples(metrics);
		assertThat(samples).contains("vigia_check_state{vigia_check=\"a\\\"} 1\\\\n\"} 1");
		// Prometheus rechaza la respuesta entera si una serie sale dos veces
		assertThat(samples.stream().map(line -> line.substring(0, line.lastIndexOf(' ')))).doesNotHaveDuplicates();
	}

	@Test
	void alAbrirseLaApiYaEstaApuntadaSuTarea() {
		JobScheduler scheduler = new JobScheduler(notifier, mock(ScheduledExecutorService.class));
		List<String> seen = new ArrayList<>();
		// desde que se abre, otro hilo puede estar leyendo la lista
		scheduler.keepOpen(() -> scheduler.vitals().forEach(vital -> seen.add(vital.task().name())));

		assertThat(seen).containsExactly("API");
	}

	@Test
	void leerlasNoTocaLaBase() {
		MetricsText metrics = metrics(List.of("web"), List.of("dump"));
		pass();
		int reads = readCount.get("dump");
		int saves = checkStates.attempts.size();
		metrics.get();

		assertThat(readCount.get("dump")).isEqualTo(reads);
		assertThat(checkStates.attempts).hasSize(saves);
	}
}
