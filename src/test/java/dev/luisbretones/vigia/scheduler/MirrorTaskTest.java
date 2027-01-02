package dev.luisbretones.vigia.scheduler;

import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ScheduledExecutorService;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.dao.DataAccessResourceFailureException;

import dev.luisbretones.vigia.alertmanager.AlertmanagerClient;
import dev.luisbretones.vigia.alertmanager.Mirror;
import dev.luisbretones.vigia.check.CheckResult;
import dev.luisbretones.vigia.config.CheckDefinition;
import dev.luisbretones.vigia.config.CheckType;
import dev.luisbretones.vigia.job.JobState;
import dev.luisbretones.vigia.state.SavedState;
import dev.luisbretones.vigia.state.ServiceStatus;
import dev.luisbretones.vigia.support.FakeAlertmanager;
import dev.luisbretones.vigia.support.InMemoryStateStore;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.atLeast;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

/**
 * El espejo contra un Alertmanager simulado. Lo que no puede pasar: dar por
 * resuelto algo que sigue caído o que no se sabe.
 */
@ExtendWith(OutputCaptureExtension.class)
class MirrorTaskTest extends JobRoundFixture {

	private static final String WEB = "VigiaCheck/web";
	private static final String DUMP = "VigiaJob/dump";
	private static final CheckResult BAD = CheckResult.failure(1, "500");

	private final FakeAlertmanager alertmanager = new FakeAlertmanager(clock);
	private final InMemoryStateStore checkStates = new InMemoryStateStore();
	private final Map<String, CheckResult> results = new HashMap<>();
	private final Map<String, SavedState> savedChecks = new HashMap<>();
	private final Map<String, JobState> savedJobs = new HashMap<>();
	private final List<Runnable> tasks = new ArrayList<>();
	private Mirror mirror = AlertmanagerClient.from(Map.of("VIGIA_ALERTMANAGER_URL", alertmanager.url())::get)
			.orElseThrow();
	private Duration later = Duration.ZERO;

	@AfterEach
	void cerrar() {
		alertmanager.close();
	}

	private MirrorTask vigia(List<String> checks, List<String> jobs, List<String> retiredChecks,
			List<String> retiredJobs) {
		tasks.clear();
		ScheduledExecutorService executor = mock(ScheduledExecutorService.class);
		CheckScheduler checkScheduler = new CheckScheduler(notifier, checkStates, executor,
				definition -> () -> results.getOrDefault(definition.name(), CheckResult.ok(1, "ok")));
		checkScheduler.start(checks.stream()
				.map(name -> new CheckDefinition(name, CheckType.HTTP, "https://ejemplo.com", 60, 2)).toList(),
				savedChecks);
		JobScheduler jobScheduler = new JobScheduler(notifier, executor);
		jobScheduler.watch(jobs.stream().map(JobRoundFixture::job).toList(), check(), states, savedJobs);
		ArgumentCaptor<Runnable> scheduled = ArgumentCaptor.forClass(Runnable.class);
		verify(executor, atLeast(1)).scheduleWithFixedDelay(scheduled.capture(), anyLong(), anyLong(), any());
		tasks.addAll(scheduled.getAllValues());
		return new MirrorTask(checkScheduler, jobScheduler, retiredChecks, retiredJobs, mirror, clock,
				() -> System.nanoTime() + later.toNanos());
	}

	private MirrorTask vigia() {
		successes.put("dump", clock.instant());
		return vigia(List.of("web"), List.of("dump"), List.of(), List.of());
	}

	/** Un minuto más: pasan todas las tareas y luego el espejo. */
	private void minute(MirrorTask task) {
		clock.advance(Duration.ofMinutes(1));
		tasks.forEach(Runnable::run);
		task.run();
	}

	private void minutes(MirrorTask task, int count) {
		for (int i = 0; i < count; i++) {
			minute(task);
		}
	}

	@Test
	void todoBienSeEnviaComoResuelto() {
		minute(vigia());

		Instant before = clock.instant().minus(Duration.ofMinutes(5));
		assertThat(alertmanager.bodies).containsExactly(
				"[{\"labels\":{\"alertname\":\"VigiaCheck\",\"vigia_name\":\"web\",\"source\":\"vigia\"},\"startsAt\":\""
						+ before + "\",\"endsAt\":\"" + before + "\"}]",
				"[{\"labels\":{\"alertname\":\"VigiaJob\",\"vigia_name\":\"dump\",\"source\":\"vigia\"},\"startsAt\":\""
						+ before + "\",\"endsAt\":\"" + before + "\"}]");
		assertThat(alertmanager.resolvedNotices).isEmpty();
	}

	@Test
	void unaCaidaSigueActivaAunqueVigiaCalleYSeResuelveAlRecuperarse() {
		MirrorTask task = vigia();
		minute(task);
		results.put("web", BAD);
		overdue.put("dump", true);
		minutes(task, 2);
		Instant start = clock.instant();
		minutes(task, 10);
		assertThat(alertmanager.firing()).containsExactly(WEB, DUMP);
		assertThat(alertmanager.startOf(WEB)).as("un solo incidente").isEqualTo(start);

		// 29 días sin un solo envío
		clock.advance(Duration.ofDays(29));
		assertThat(alertmanager.firing()).containsExactly(WEB, DUMP);

		results.clear();
		minute(task);
		assertThat(alertmanager.firing()).containsExactly(DUMP);
		assertThat(alertmanager.resolvedNotices).containsExactly(WEB);
	}

	@Test
	void unaCaidaCortaTambienSeResuelveYOtraNuevaVuelveASalir() {
		MirrorTask task = vigia();
		results.put("web", BAD);
		minutes(task, 2);
		assertThat(alertmanager.firing()).containsExactly(WEB);
		results.clear();
		minute(task);
		assertThat(alertmanager.firing()).isEmpty();
		results.put("web", BAD);
		minutes(task, 2);

		assertThat(alertmanager.firing()).containsExactly(WEB);
		assertThat(alertmanager.resolvedNotices).containsExactly(WEB);
	}

	@Test
	void siAlertmanagerSeReiniciaLaCaidaVuelveAlMinutoSiguiente() {
		MirrorTask task = vigia();
		results.put("web", BAD);
		minutes(task, 2);
		alertmanager.restart();
		minute(task);

		assertThat(alertmanager.firing()).containsExactly(WEB);
		assertThat(alertmanager.resolvedNotices).isEmpty();
	}

	// --- lo que no se sabe no se envía ---

	@Test
	void conLaBaseRehechaUnTrabajoCaidoNoSeResuelveSinUnaCopiaNueva() {
		MirrorTask before = vigia(List.of("web"), List.of("dump"), List.of(), List.of());
		overdue.put("dump", true);
		minute(before);
		assertThat(alertmanager.firing()).containsExactly(DUMP);

		// sin estado guardado, y la vigilancia empieza ahora
		overdue.clear();
		MirrorTask after = vigia(List.of("web"), List.of("dump"), List.of(), List.of());
		minutes(after, 3);
		assertThat(alertmanager.resolvedNotices).isEmpty();

		successes.put("dump", clock.instant());
		minute(after);
		assertThat(alertmanager.resolvedNotices).containsExactly(DUMP);
	}

	@Test
	void recienArrancadaNoEnviaNada() {
		vigia().run();

		assertThat(alertmanager.bodies).isEmpty();
	}

	@Test
	void trasReiniciarVigiaLoCaidoNoSeResuelve() {
		MirrorTask before = vigia();
		results.put("web", BAD);
		overdue.put("dump", true);
		minutes(before, 2);
		assertThat(alertmanager.firing()).containsExactly(WEB, DUMP);

		savedChecks.putAll(checkStates.rows);
		savedJobs.putAll(rows);
		MirrorTask after = vigia();
		after.run();
		minutes(after, 3);

		assertThat(alertmanager.firing()).containsExactly(WEB, DUMP);
		assertThat(alertmanager.resolvedNotices).isEmpty();
	}

	@Test
	void trasReiniciarSinSaberQueEstabaCaidoElPrimerFalloNoLoResuelve() {
		MirrorTask before = vigia();
		results.put("web", BAD);
		minutes(before, 2);
		// la base no guardó la caída: arranca en UP y el primer fallo no llega al
		// umbral
		MirrorTask after = vigia();
		minute(after);

		assertThat(alertmanager.firing()).containsExactly(WEB);
		assertThat(alertmanager.resolvedNotices).isEmpty();
	}

	@Test
	void conLaBaseCaidaUnTrabajoCaidoNoSeResuelveNiSeEnvia() {
		MirrorTask task = vigia();
		overdue.put("dump", true);
		minute(task);
		assertThat(alertmanager.firing()).containsExactly(DUMP);
		alertmanager.drain();

		reads.put("dump", () -> {
			throw new DataAccessResourceFailureException("caída");
		});
		minutes(task, 20);

		assertThat(alertmanager.drain()).doesNotContain(DUMP).contains(WEB);
		assertThat(alertmanager.firing()).containsExactly(DUMP);
	}

	@Test
	void unaRecuperacionSinGuardarNoSeResuelveHastaGuardarse() {
		MirrorTask task = vigia();
		results.put("web", BAD);
		minutes(task, 2);
		results.clear();
		checkStates.failing = true;
		minutes(task, 3);
		assertThat(alertmanager.firing()).containsExactly(WEB);

		checkStates.failing = false;
		minute(task);
		assertThat(alertmanager.firing()).isEmpty();
	}

	@Test
	void loQueDejaDePasarDejaDeEnviarse() {
		MirrorTask task = vigia();
		minute(task);
		alertmanager.drain();
		later = Duration.ofMinutes(7);
		task.run();

		assertThat(alertmanager.bodies).isEmpty();
	}

	@Test
	void elEstadoSeMiraAlEnviarYNoAlEmpezar() {
		List<String> sent = new ArrayList<>();
		Mirror real = mirror;
		mirror = (alertname, name, startsAt, endsAt) -> {
			sent.add(name + (endsAt.isAfter(clock.instant()) ? " caída" : " bien"));
			// mientras se envía la primera, web cae
			if (sent.size() == 1) {
				results.put("web", BAD);
				tasks.forEach(Runnable::run);
				tasks.forEach(Runnable::run);
			}
			return real.send(alertname, name, startsAt, endsAt);
		};
		MirrorTask task = vigia(List.of("otra", "web"), List.of(), List.of(), List.of());
		tasks.forEach(Runnable::run);
		tasks.forEach(Runnable::run);
		task.run();

		assertThat(sent).containsExactly("otra bien");
	}

	// --- retirados ---

	@Test
	void loRetiradoDelYamlSeResuelve() {
		MirrorTask before = vigia();
		results.put("web", BAD);
		overdue.put("dump", true);
		minutes(before, 2);

		MirrorTask after = vigia(List.of("otra"), List.of("fotos"), List.of("web"), List.of("dump"));
		minute(after);

		assertThat(alertmanager.firing()).isEmpty();
		assertThat(alertmanager.resolvedNotices).containsExactlyInAnyOrder(WEB, DUMP);
	}

	@Test
	void unCheckRetiradoNoResuelveUnTrabajoConSuMismoNombre() {
		overdue.put("dump", true);
		MirrorTask task = vigia(List.of("web"), List.of("dump"), List.of("dump"), List.of());
		minutes(task, 2);

		assertThat(alertmanager.firing()).containsExactly(DUMP);
	}

	// --- fallos de Alertmanager ---

	@Test
	void lasCaidasVanPrimeroYSinRespuestaSeDejaElResto(CapturedOutput output) {
		List<String> tried = new ArrayList<>();
		mirror = (alertname, name, startsAt, endsAt) -> {
			tried.add(name);
			throw new IOException("http://usuario:clave-secreta@interno/");
		};
		results.put("b", BAD);
		MirrorTask task = vigia(List.of("a", "b"), List.of("dump"), List.of("vieja"), List.of());
		minutes(task, 2);

		assertThat(tried).containsExactly("a", "b");
		assertThat(output.getAll()).contains("IOException").doesNotContain("clave-secreta");
	}

	@Test
	void unaQueAlertmanagerRechazaNoAfectaALasDemas(CapturedOutput output) {
		List<String> tried = new ArrayList<>();
		mirror = (alertname, name, startsAt, endsAt) -> {
			tried.add(name);
			return name.equals("a") ? 400 : 200;
		};
		successes.put("dump", clock.instant());
		MirrorTask task = vigia(List.of("a", "b"), List.of("dump"), List.of("vieja"), List.of("viejo"));
		minutes(task, 3);

		assertThat(tried.subList(0, 5)).containsExactly("a", "b", "dump", "vieja", "viejo");
		assertThat(output.getAll()).containsOnlyOnce("HTTP 400");
	}

	@Test
	void nadaDeLoQueFalleEscapaNiCambiaLosAvisos() {
		mirror = (alertname, name, startsAt, endsAt) -> {
			throw new StackOverflowError();
		};
		MirrorTask task = vigia();
		results.put("web", BAD);
		minutes(task, 3);

		assertThat(notifier.delivered).hasSize(1);
		assertThat(checkStates.rows.get("web").status()).isEqualTo(ServiceStatus.DOWN);
	}

	@Test
	void alPararVigiaDejaDeEnviarYConservaLaInterrupcion() {
		List<String> tried = new ArrayList<>();
		mirror = (alertname, name, startsAt, endsAt) -> {
			tried.add(name);
			throw new InterruptedException();
		};
		MirrorTask task = vigia();
		tasks.forEach(Runnable::run);
		task.run();

		assertThat(Thread.interrupted()).isTrue();
		assertThat(tried).hasSize(1);
	}

	@Test
	void unNombreDeLaBaseNoEnsuciaElLog(CapturedOutput output) {
		mirror = (alertname, name, startsAt, endsAt) -> 400;
		minute(vigia(List.of("web"), List.of(), List.of(), List.of("viejo\nERROR falso")));

		assertThat(output.getAll()).doesNotContain("\nERROR falso");
	}
}
