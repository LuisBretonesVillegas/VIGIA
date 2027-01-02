package dev.luisbretones.vigia.scheduler;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.jdbc.core.JdbcTemplate;

import dev.luisbretones.vigia.job.JobDefinition;
import dev.luisbretones.vigia.job.JobState;
import dev.luisbretones.vigia.job.RunOutcome;
import dev.luisbretones.vigia.job.SizeLimit;
import dev.luisbretones.vigia.persistence.JdbcReportStore;
import dev.luisbretones.vigia.persistence.JdbcRunStore;
import dev.luisbretones.vigia.persistence.JdbcStateStore;
import dev.luisbretones.vigia.report.ReportFacts;
import dev.luisbretones.vigia.report.ReportStore;
import dev.luisbretones.vigia.state.SavedState;
import dev.luisbretones.vigia.state.ServiceStatus;
import dev.luisbretones.vigia.support.MutableClock;

import static org.assertj.core.api.Assertions.assertThat;

/** El informe de los lunes a las 09:00. El 14 de junio de 2027 es lunes. */
class ReportTaskTest extends JobTaskFixture {

	private static final Instant LUNES = at("2027-06-14T09:00:00+02:00");
	private static final JobDefinition FOTOS = job("dump-fotos", "0 2 * * *", 2);

	private final AtomicLong nanos = new AtomicLong();
	private boolean databaseDown;
	private boolean saveFails;
	private JobRound round;

	@BeforeEach
	void semanaAnteriorYaAtendida() {
		handled(LUNES.minus(Duration.ofDays(7)));
		go(at("2027-06-13T12:00:00+02:00"));
	}

	private void handled(Instant slot) {
		new JdbcTemplate(database.owner()).update("UPDATE weekly_report SET last_slot = ?::timestamptz",
				slot.toString());
	}

	private ReportStore store() {
		ReportStore real = new JdbcReportStore(database.app());
		return new ReportStore() {
			@Override
			public Instant lastSlot() {
				fail(databaseDown);
				return real.lastSlot();
			}

			@Override
			public void saveSlot(Instant slot) {
				fail(databaseDown || saveFails);
				real.saveSlot(slot);
			}

			@Override
			public ReportFacts facts(List<String> jobIds, Instant since) {
				fail(databaseDown);
				return real.facts(jobIds, since);
			}

			private void fail(boolean broken) {
				if (broken) {
					throw new DataAccessResourceFailureException("clave-secreta");
				}
			}
		};
	}

	/** Objetos nuevos, como tras un arranque, con una pasada de los trabajos. */
	private ReportTask reporting(JobDefinition... jobs) {
		Map<String, JobTask> tasks = new LinkedHashMap<>();
		for (JobDefinition job : jobs) {
			tasks.put(job.id(), arranque(job));
		}
		round = new JobRound(tasks, notifier, nanos::get);
		round.run();
		return new ReportTask(List.copyOf(tasks.keySet()), round::summaries, store(), clock, notifier);
	}

	private void success(String jobId, String madrid, Long bytes) {
		new JdbcRunStore(database.app(), new MutableClock(at(madrid), clock.getZone())).save(jobId, UUID.randomUUID(),
				RunOutcome.SUCCESS, null, bytes);
	}

	private List<String> reports() {
		return notifier.delivered.stream().filter(text -> text.startsWith("📋")).toList();
	}

	private void runUntilItStopsWaiting(ReportTask task) {
		for (int minute = 0; minute < 15; minute++) {
			task.run();
			assertThat(reports()).as("minuto %d", minute).isEmpty();
		}
		task.run();
	}

	private String onlyReport() {
		assertThat(reports()).hasSize(1);
		return reports().getFirst();
	}

	// --- cuándo sale ---

	@Test
	void unInstanteAntesNadaYALas9UnoSolo() {
		ReportTask task = reporting();
		go(LUNES.minusNanos(1));
		task.run();
		assertThat(reports()).isEmpty();

		go(LUNES);
		task.run();
		task.run();
		go(LUNES.plus(Duration.ofDays(6)));
		task.run();

		assertThat(onlyReport()).contains("14/06/2027").contains("Próximo informe: lunes 21/06/2027 a las 09:00");
	}

	// el domingo de cada cambio dura 23 o 25 horas
	@ParameterizedTest
	@CsvSource({"2027-03-22T09:00:00+01:00,2027-03-29T09:00:00+02:00",
			"2027-10-25T09:00:00+02:00,2027-11-01T09:00:00+01:00"})
	void conElCambioDeHoraSigueSiendoALas9DeMadrid(String before, String after) {
		handled(at(before));
		clock.advance(Duration.between(clock.instant(), at(after).minusSeconds(1)));
		ReportTask task = reporting();
		task.run();
		assertThat(reports()).isEmpty();

		go(at(after));
		task.run();
		assertThat(reports()).hasSize(1);
	}

	@Test
	void reiniciarNiLoRepiteNiLoPierde() {
		go(LUNES.plusSeconds(3600));
		reporting().run();
		reporting().run();

		assertThat(reports()).hasSize(1);
	}

	@Test
	void trasTresSemanasParadaSaleUnoSoloAlVolver() {
		go(LUNES.plus(Duration.ofDays(15)));
		ReportTask task = reporting();
		task.run();
		task.run();

		assertThat(onlyReport()).contains("29/06/2027").contains("lunes 05/07/2027");
	}

	@Test
	void unaInstalacionNuevaEsperaAlLunes() {
		handled(clock.instant());
		ReportTask task = reporting();
		task.run();
		assertThat(reports()).isEmpty();

		go(LUNES);
		task.run();
		assertThat(reports()).hasSize(1);
	}

	@Test
	void conTelegramCaidoSeReintentaConElTextoDeEseMomento() {
		ReportTask task = reporting(DUMP);
		go(LUNES);
		notifier.failing = true;
		task.run();
		assertThat(reports()).isEmpty();

		notifier.failing = false;
		new JdbcStateStore(database.app()).save("web", new SavedState(ServiceStatus.DOWN, null));
		task.run();
		task.run();

		assertThat(onlyReport()).contains("web");
	}

	@Test
	void siSoloFallaElApunteNoSeVuelveAEnviar() {
		ReportTask task = reporting();
		go(LUNES);
		saveFails = true;
		task.run();
		task.run();
		saveFails = false;
		task.run();
		reporting().run();

		assertThat(reports()).hasSize(1);
	}

	@Test
	void conLaBaseCaidaEsperaYNoDiceNada() {
		ReportTask task = reporting();
		go(LUNES);
		databaseDown = true;
		task.run();
		assertThat(notifier.attempts).isEmpty();

		databaseDown = false;
		task.run();
		assertThat(reports()).hasSize(1);
	}

	// si no, no habría informes hasta esa fecha
	@Test
	void unRelojAdelantadoYCorregidoNoApagaLosInformes() {
		handled(at("2028-01-03T09:00:00+01:00"));
		ReportTask task = reporting();
		task.run();
		assertThat(reports()).isEmpty();

		go(LUNES);
		task.run();
		assertThat(reports()).hasSize(1);
	}

	// 10 minutos adelantado: el informe del lunes salió a las 08:50 de verdad
	@Test
	void corregirUnRelojAlgoAdelantadoNoRepiteElInforme() {
		go(LUNES);
		reporting().run();
		go(LUNES.minus(Duration.ofMinutes(10)));
		ReportTask task = reporting();
		task.run();
		go(LUNES);
		task.run();
		assertThat(reports()).hasSize(1);

		go(LUNES.plus(Duration.ofDays(7)));
		task.run();
		assertThat(reports()).as("el siguiente sí").hasSize(2);
	}

	@Test
	void unRelojAdelantadoTresSemanasTampocoApagaLosInformes() {
		handled(LUNES.plus(Duration.ofDays(14)));
		ReportTask task = reporting();
		task.run();
		go(LUNES);
		task.run();

		assertThat(reports()).hasSize(1);
	}

	@Test
	void laEsperaPorUnTrabajoNoLeidoVuelveAEmpezarCadaSemana() {
		go(LUNES);
		ReportTask task = new ReportTask(List.of(ID), Map::of, store(), clock, notifier);
		runUntilItStopsWaiting(task);
		assertThat(reports()).hasSize(1);
		notifier.delivered.clear();

		go(LUNES.plus(Duration.ofDays(7)));
		runUntilItStopsWaiting(task);
		assertThat(reports()).hasSize(1);
	}

	// la base acaba de volver: la pasada siguiente los leerá
	@Test
	void siUnTrabajoNoSePudoLeerEsperaALaPasadaSiguiente() {
		watchStore().watchedSince(ID, VISTO);
		success(ID, "2027-06-14T02:10:00+02:00", null);
		go(LUNES);
		reporting(DUMP);
		Map<String, JobSummary> unread = new LinkedHashMap<>();
		ReportTask task = new ReportTask(List.of(ID), () -> unread, store(), clock, notifier);
		task.run();
		assertThat(reports()).isEmpty();

		unread.putAll(round.summaries());
		task.run();
		assertThat(onlyReport()).contains("Trabajos bien: 1 de 1");
	}

	// --- qué dice ---

	@Test
	void sinTrabajosLoDiceYNoHablaDeQueVayanBien() {
		ReportTask task = reporting();
		go(LUNES);
		task.run();

		assertThat(onlyReport()).contains("Sin trabajos declarados").contains("Checks caídos: ninguno")
				.doesNotContain("bien");
	}

	@Test
	void unTrabajoConSuCopiaEstaBienYSeCuentanLasDeLaSemana() {
		watchStore().watchedSince(ID, VISTO);
		success(ID, "2027-06-07T08:59:00+02:00", null);
		success(ID, "2027-06-13T02:10:00+02:00", null);
		failAt("2027-06-13T20:00:00+02:00");
		success(ID, "2027-06-14T02:10:00+02:00", null);
		go(LUNES);
		ReportTask task = reporting(DUMP);
		task.run();

		assertThat(onlyReport()).contains("Trabajos bien: 1 de 1").contains("Avisos: 2 de éxito y 1 de fallo")
				.doesNotContain("Atención");
	}

	@Test
	void unTrabajoCaidoNoEstaBienYDiceSuUltimoAviso() {
		watchStore().watchedSince(ID, VISTO);
		watchStore().watchedSince(FOTOS.id(), VISTO);
		success(ID, "2027-06-14T02:10:00+02:00", null);
		success(FOTOS.id(), "2027-06-11T02:10:00+02:00", null);
		go(LUNES);
		ReportTask task = reporting(DUMP, FOTOS);
		task.run();

		assertThat(onlyReport()).contains("Trabajos bien: 1 de 2")
				.contains("dump-fotos (caído, último aviso de éxito 11/06/2027)");
	}

	// la copia cortada también ha llegado como un éxito: llamarla buena haría
	// restaurarla o borrar la anterior
	@ParameterizedTest
	@ValueSource(booleans = {false, true})
	void unaCopiaDemasiadoPequenaNuncaSaleComoBuena(boolean thenFails) {
		JobDefinition sized = new JobDefinition(ID, DUMP.schedule(), null, new SizeLimit(50, null));
		watchStore().watchedSince(ID, VISTO.minus(Duration.ofDays(10)));
		for (int day = 9; day < 14; day++) {
			success(ID, "2027-06-" + (day < 10 ? "0" : "") + day + "T02:10:00+02:00", 1000L);
		}
		success(ID, "2027-06-14T02:10:00+02:00", 1L);
		if (thenFails) {
			failAt("2027-06-14T08:00:00+02:00");
		}
		go(LUNES);
		ReportTask task = reporting(sized);
		task.run();

		assertThat(onlyReport()).contains("Trabajos bien: 0 de 1").contains(ID + " (caído").doesNotContain("buena");
	}

	@Test
	void unTrabajoSinNingunaCopiaNoEstaBien() {
		go(LUNES);
		ReportTask task = reporting(DUMP);
		task.run();

		assertThat(onlyReport()).contains("Trabajos bien: 0 de 1").contains(ID + " (aún no ha hecho ninguna copia)");
	}

	// una copia de antes de retirarlo no dice nada de ahora
	@Test
	void unTrabajoRepuestoSinCopiasNuevasNoEstaBien() {
		watchStore().watchedSince(ID, VISTO);
		success(ID, "2027-06-13T02:10:00+02:00", null);
		watchStore().retireMissing(List.of());
		go(LUNES);
		ReportTask task = reporting(DUMP);
		task.run();

		assertThat(onlyReport()).contains("Trabajos bien: 0 de 1").contains("aún no ha hecho ninguna copia");
	}

	@Test
	void unTrabajoRetiradoNiSaleNiSeCuenta() {
		watchStore().watchedSince(FOTOS.id(), VISTO);
		success(FOTOS.id(), "2027-06-13T02:10:00+02:00", null);
		watchStore().watchedSince(ID, VISTO);
		success(ID, "2027-06-14T02:10:00+02:00", null);
		watchStore().retireMissing(List.of(ID));
		go(LUNES);
		ReportTask task = reporting(DUMP);
		task.run();

		assertThat(onlyReport()).contains("Trabajos bien: 1 de 1").contains("Avisos: 1 de éxito y 0 de fallo")
				.doesNotContain("fotos");
	}

	// dos Vigías con la misma base: la otra lo ha retirado
	@Test
	void unTrabajoDeclaradoQueConstaRetiradoNoEstaBien() {
		watchStore().watchedSince(ID, VISTO);
		success(ID, "2027-06-14T02:10:00+02:00", null);
		go(LUNES);
		ReportTask task = reporting(DUMP);
		watchStore().retireMissing(List.of());
		task.run();

		assertThat(onlyReport()).contains("Trabajos bien: 0 de 1").contains(ID + " (consta como retirado)");
	}

	@Test
	void unTrabajoQueNoSePudoLeerEnLaUltimaPasadaNoEstaBien() {
		watchStore().watchedSince(ID, VISTO);
		success(ID, "2027-06-14T02:10:00+02:00", null);
		go(LUNES);
		ReportTask task = new ReportTask(List.of(ID), Map::of, store(), clock, notifier);
		runUntilItStopsWaiting(task);

		assertThat(onlyReport()).contains("Trabajos bien: 0 de 1").contains(ID + " (no se ha podido leer)");
	}

	@Test
	void conLaVigilanciaAtascadaNadaEstaBien() {
		watchStore().watchedSince(ID, VISTO);
		success(ID, "2027-06-14T02:10:00+02:00", null);
		go(LUNES);
		ReportTask task = reporting(DUMP);
		nanos.addAndGet(Duration.ofMinutes(16).toNanos());
		runUntilItStopsWaiting(task);

		assertThat(onlyReport()).contains("Trabajos bien: 0 de 1").contains("no se ha podido leer");
	}

	// el equipo estuvo suspendido y la pasada aún no ha vuelto a mirar
	@Test
	void unTrabajoConElPlazoYaVencidoNoEstaBienAunqueNadieLoHayaVisto() {
		watchStore().watchedSince(ID, VISTO);
		success(ID, "2027-06-14T02:10:00+02:00", null);
		go(at("2027-06-14T02:11:00+02:00"));
		ReportTask task = reporting(DUMP);
		go(at("2027-06-15T04:00:00+02:00"));
		task.run();

		assertThat(onlyReport()).contains("Trabajos bien: 0 de 1")
				.contains(ID + " (plazo vencido, último aviso de éxito 14/06/2027)");
	}

	@Test
	void antesDeLaPrimeraPasadaEspera() {
		go(LUNES);
		Map<String, JobTask> tasks = Map.of(ID, arranque());
		JobRound unstarted = new JobRound(tasks, notifier, nanos::get);
		ReportTask task = new ReportTask(List.of(ID), unstarted::summaries, store(), clock, notifier);
		task.run();
		assertThat(reports()).isEmpty();

		unstarted.run();
		task.run();
		assertThat(reports()).hasSize(1);
	}

	@Test
	void unTrabajoMensualEnPlazoDiceQueNoHaHabidoCopiaEstaSemana() {
		JobDefinition monthly = job(ID, "0 2 1 * *", 2);
		watchStore().watchedSince(ID, at("2027-05-20T00:00:00+02:00"));
		success(ID, "2027-06-01T02:10:00+02:00", null);
		go(LUNES);
		ReportTask task = reporting(monthly);
		task.run();

		assertThat(onlyReport()).contains("Trabajos bien: 0 de 1")
				.contains(ID + " (en plazo, último aviso de éxito 01/06/2027)");
	}

	@Test
	void diceQuienAprendeSuTamanoYQuienHaCrecidoAMasDelDoble() {
		JobDefinition learning = new JobDefinition("aprende", DUMP.schedule(), null, new SizeLimit(50, null));
		JobDefinition grown = new JobDefinition("crece", DUMP.schedule(), null, new SizeLimit(50, null));
		JobDefinition same = new JobDefinition("igual", DUMP.schedule(), null, new SizeLimit(50, null));
		for (JobDefinition job : List.of(learning, grown, same)) {
			watchStore().watchedSince(job.id(), VISTO.minus(Duration.ofDays(10)));
		}
		for (int day = 10; day <= 14; day++) {
			String at = "2027-06-" + day + "T0";
			if (day > 11) {
				success("aprende", at + "2:10:00+02:00", 1000L);
			}
			success("crece", at + "1:10:00+02:00", 1000L);
			success("igual", at + "1:10:00+02:00", 1000L);
		}
		success("crece", "2027-06-14T02:10:00+02:00", 2001L);
		success("igual", "2027-06-14T02:10:00+02:00", 2000L);
		go(LUNES);
		ReportTask task = reporting(learning, grown, same);
		task.run();

		assertThat(onlyReport()).contains("Trabajos bien: 3 de 3").contains("aprende (3 de 5)")
				.contains("crece (2,0 kB (2001 bytes), lo normal 1,0 kB (1000 bytes))").doesNotContain("igual");
	}

	@Test
	void losChecksCaidosSalenEnUnaLineaYRecortados() {
		new JdbcStateStore(database.app()).save("web\n🟢 falso", new SavedState(ServiceStatus.DOWN, null));
		new JdbcStateStore(database.app()).save("x".repeat(5000), new SavedState(ServiceStatus.DOWN, null));
		new JdbcStateStore(database.app()).save("bueno", new SavedState(ServiceStatus.UP, null));
		ReportTask task = reporting();
		go(LUNES);
		task.run();

		assertThat(onlyReport()).contains("web 🟢 falso").doesNotContain("bueno").contains("Próximo informe")
				.hasSizeLessThan(1000);
	}

	@Test
	void conMuchosTrabajosElInformeCabeYDiceElSiguiente() {
		List<JobDefinition> jobs = new ArrayList<>();
		for (int i = 0; i < 60; i++) {
			jobs.add(job("x".repeat(60) + i, "0 2 * * *", 2));
		}
		go(LUNES);
		ReportTask task = reporting(jobs.toArray(JobDefinition[]::new));
		task.run();

		assertThat(onlyReport()).contains("0 de 60").contains("y 40 más").contains("Próximo informe")
				.hasSizeLessThanOrEqualTo(4000);
	}

	@Test
	void noCambiaElEstadoDeNingunTrabajo() {
		go(LUNES);
		ReportTask task = reporting(DUMP);
		JobState before = row();
		task.run();

		assertThat(row()).isEqualTo(before);
	}
}
