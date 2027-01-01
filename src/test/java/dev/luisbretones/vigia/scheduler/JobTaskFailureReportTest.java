package dev.luisbretones.vigia.scheduler;

import java.sql.SQLException;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.jdbc.core.JdbcTemplate;

import dev.luisbretones.vigia.job.JobDeadlineCheck;
import dev.luisbretones.vigia.job.JobState;
import dev.luisbretones.vigia.job.JobWatchStore;
import dev.luisbretones.vigia.job.RunOutcome;
import dev.luisbretones.vigia.job.RunStore;
import dev.luisbretones.vigia.job.SaveResult;
import dev.luisbretones.vigia.state.ServiceStatus;

import static org.assertj.core.api.Assertions.assertThat;

/** Un aviso de fallo da la alerta sin esperar al plazo. */
@ExtendWith(OutputCaptureExtension.class)
class JobTaskFailureReportTest extends JobTaskFixture {

	private static final String SECRET = "jdbc:postgresql://db/vigia?password=clave-secreta";
	private static final String FALLO = fallo("10/06/2027 02:10");
	private static final String VERDE = recuperado("11/06/2027 04:00");

	/** La consulta que falla, o null si la base va bien. */
	private String broken;
	private int breaks;

	private void maybeBreak(String query) {
		if (query.equals(broken)) {
			breaks++;
			throw new DataAccessResourceFailureException(SECRET, new SQLException(SECRET, "08006"));
		}
	}

	/** La tarea real, con una lectura que se puede romper consulta a consulta. */
	private JobTask breakableTask() {
		RunStore runs = runStore();
		JobWatchStore watches = watchStore();
		RunStore breakableRuns = new RunStore() {
			@Override
			public SaveResult save(String jobId, UUID runId, RunOutcome outcome, Instant finishedAt) {
				return runs.save(jobId, runId, outcome, finishedAt);
			}

			@Override
			public Optional<Instant> lastSuccess(String jobId) {
				maybeBreak("lastSuccess");
				return runs.lastSuccess(jobId);
			}

			@Override
			public Optional<Instant> lastFailure(String jobId) {
				maybeBreak("lastFailure");
				return runs.lastFailure(jobId);
			}

			@Override
			public int discardFutureFailures(String jobId, Instant now) {
				maybeBreak("discardFailures");
				return runs.discardFutureFailures(jobId, now);
			}

			@Override
			public int discardFutureSuccesses(String jobId, Instant now) {
				maybeBreak("discard");
				return runs.discardFutureSuccesses(jobId, now);
			}
		};
		JobWatchStore breakableWatches = new JobWatchStore() {
			@Override
			public Instant watchedSince(String jobId, Instant now) {
				maybeBreak("watchedSince");
				return watches.watchedSince(jobId, now);
			}

			@Override
			public void retireMissing(Collection<String> declaredIds) {
				watches.retireMissing(declaredIds);
			}
		};
		return new JobTask(DUMP, new JobDeadlineCheck(breakableRuns, breakableWatches, clock),
				new JobState(ServiceStatus.UP, null, null), notifier, stateStore());
	}

	/** Vigilado desde las 00:20 del 10 de junio; vence a las 04:00. */
	private JobTask vigilado() {
		JobTask task = arranque();
		task.run();
		return task;
	}

	/** Caído por un fallo de las 02:10. */
	private JobTask caidoPorFallo() {
		JobTask task = vigilado();
		failAt("2027-06-10T02:10:00+02:00");
		pasadaEn(task, "2027-06-10T02:11:00+02:00");
		return task;
	}

	@Test
	void unFalloEnPlazoDaUnaSolaAlertaConSuHoraDeMadrid() {
		JobTask task = caidoPorFallo();
		assertThat(notifier.delivered).containsExactly(FALLO);
		assertThat(row()).isEqualTo(down(null, null));

		task.run();
		pasadaEn(task, "2027-06-10T03:00:00+02:00");

		assertThat(notifier.attempts).containsExactly(FALLO);
	}

	@ParameterizedTest
	@CsvSource({"2027-10-31T02:30:00+02:00, 31/10/2027 02:30", "2027-10-31T02:30:00+01:00, 31/10/2027 02:30",
			"2027-03-28T03:30:00+02:00, 28/03/2027 03:30"})
	void conCambioDeHoraElTextoLlevaLaHoraDeMadrid(String received, String text) {
		go(at(received).minusSeconds(3600));
		JobTask task = vigilado();
		failAt(received);

		pasadaEn(task, received);

		assertThat(notifier.delivered).containsExactly(fallo(text));
	}

	@Test
	void unFalloYDespuesElPlazoVencidoSonUnSoloIncidente() {
		JobTask task = caidoPorFallo();

		pasadaEn(task, "2027-06-10T04:00:00+02:00");
		pasadaEn(task, "2027-06-12T04:00:00+02:00");

		assertThat(notifier.attempts).containsExactly(FALLO);
	}

	@Test
	void siAlMirarYaHaVencidoElTextoEsElDelFallo() {
		JobTask task = vigilado();
		failAt("2027-06-10T02:10:00+02:00");

		pasadaEn(task, "2027-06-10T05:00:00+02:00");
		task.run();

		assertThat(notifier.attempts).containsExactly(FALLO);
	}

	@Test
	void vencidoElPlazoUnFalloNoRepiteYTrasRecuperarseElSiguienteSiAvisa() {
		JobTask task = vigilado();
		pasadaEn(task, "2027-06-10T04:00:00+02:00");
		failAt("2027-06-10T05:00:00+02:00");
		pasadaEn(task, "2027-06-10T05:00:00+02:00");
		assertThat(notifier.attempts).containsExactly(caida("10/06/2027 04:00"));

		successAt("2027-06-10T06:00:00+02:00");
		pasadaEn(task, "2027-06-10T06:00:00+02:00");
		failAt("2027-06-10T06:30:00+02:00");
		pasadaEn(task, "2027-06-10T06:30:00+02:00");

		assertThat(notifier.delivered).containsExactly(caida("10/06/2027 04:00"), VERDE, fallo("10/06/2027 06:30"));
	}

	@Test
	void dosFallosSeguidosDanUnaAlerta() {
		JobTask task = vigilado();
		failAt("2027-06-10T02:10:00+02:00");
		failAt("2027-06-10T02:15:00+02:00");
		pasadaEn(task, "2027-06-10T02:16:00+02:00");
		failAt("2027-06-10T02:20:00+02:00");
		pasadaEn(task, "2027-06-10T02:21:00+02:00");

		assertThat(notifier.attempts).containsExactly(fallo("10/06/2027 02:15"));
	}

	@Test
	void unExitoDaUnVerdeYUnFalloNuevoOtraAlerta() {
		JobTask task = caidoPorFallo();

		successAt("2027-06-10T02:30:00+02:00");
		pasadaEn(task, "2027-06-10T02:31:00+02:00");
		task.run();
		assertThat(notifier.delivered).containsExactly(FALLO, VERDE);
		assertThat(row().status()).isEqualTo(ServiceStatus.UP);

		failAt("2027-06-10T02:40:00+02:00");
		pasadaEn(task, "2027-06-10T02:41:00+02:00");

		assertThat(notifier.delivered).containsExactly(FALLO, VERDE, fallo("10/06/2027 02:40"));
	}

	@Test
	void niElTiempoNiOtroFalloNiUnExitoAnteriorRecuperan() {
		JobTask task = caidoPorFallo();

		pasadaEn(task, "2027-06-10T03:00:00+02:00");
		failAt("2027-06-10T03:10:00+02:00");
		pasadaEn(task, "2027-06-10T03:11:00+02:00");
		// recibido antes que el fallo, aunque se guarde ahora
		successAt("2027-06-10T02:00:00+02:00");
		pasadaEn(task, "2027-06-10T03:20:00+02:00");
		pasadaEn(arranque(), "2027-06-11T01:00:00+02:00");

		assertThat(notifier.attempts).containsExactly(FALLO);
		assertThat(row().status()).isEqualTo(ServiceStatus.DOWN);
	}

	@Test
	void caidoPorPlazoUnExitoSeguidoDeUnFalloNoRecuperaYElExitoSiguienteSi() {
		JobTask task = vigilado();
		pasadaEn(task, "2027-06-10T04:00:00+02:00");
		successAt("2027-06-10T05:00:00+02:00");
		failAt("2027-06-10T05:30:00+02:00");

		pasadaEn(task, "2027-06-10T06:00:00+02:00");
		task.run();
		assertThat(notifier.attempts).containsExactly(caida("10/06/2027 04:00"));
		assertThat(row().status()).isEqualTo(ServiceStatus.DOWN);

		successAt("2027-06-10T07:00:00+02:00");
		pasadaEn(task, "2027-06-10T07:00:00+02:00");

		assertThat(notifier.delivered).containsExactly(caida("10/06/2027 04:00"), VERDE);
	}

	@Test
	void entreDosPasadasMandaLoUltimoQueHaLlegado() {
		JobTask task = vigilado();
		failAt("2027-06-10T02:00:00+02:00");
		successAt("2027-06-10T02:05:00+02:00");
		pasadaEn(task, "2027-06-10T02:06:00+02:00");
		assertThat(notifier.attempts).isEmpty();

		successAt("2027-06-10T02:07:00+02:00");
		failAt("2027-06-10T02:10:00+02:00");
		pasadaEn(task, "2027-06-10T02:11:00+02:00");

		assertThat(notifier.delivered).containsExactly(FALLO);
	}

	@ParameterizedTest
	@ValueSource(strings = {"watchedSince", "lastFailure", "discard", "lastSuccess", "discardFailures"})
	void siUnaConsultaFallaElFalloAvisaEnLaPasadaSiguiente(String query, CapturedOutput output) {
		JobTask task = breakableTask();
		task.run();
		failAt("2027-06-10T02:10:00+02:00");

		broken = query;
		pasadaEn(task, "2027-06-10T02:11:00+02:00");
		assertThat(breaks).isEqualTo(1);
		assertThat(notifier.attempts).isEmpty();

		broken = null;
		pasadaEn(task, "2027-06-10T02:12:00+02:00");
		task.run();

		assertThat(notifier.delivered).containsExactly(FALLO);
		assertThat(output.getAll()).doesNotContain("clave-secreta");
	}

	@ParameterizedTest
	@ValueSource(strings = {"watchedSince", "lastFailure", "discard", "lastSuccess", "discardFailures"})
	void unFalloFuturoNoSePierdeSiLaLecturaFallaAMedias(String query) {
		JobTask task = breakableTask();
		task.run();
		failAt("2027-07-01T02:10:00+02:00");

		broken = query;
		pasadaEn(task, "2027-06-10T02:11:00+02:00");
		assertThat(breaks).isEqualTo(1);
		assertThat(notifier.attempts).isEmpty();

		broken = null;
		pasadaEn(task, "2027-06-10T02:12:00+02:00");
		task.run();

		assertThat(notifier.delivered).containsExactly(fallo("01/07/2027 02:10"));
	}

	@Test
	void unFalloGuardadoAntesDeReiniciarAvisaDespues() {
		vigilado();
		failAt("2027-06-10T02:10:00+02:00");

		pasadaEn(arranque(), "2027-06-10T02:11:00+02:00");

		assertThat(notifier.delivered).containsExactly(FALLO);
	}

	@Test
	void caidoPorFalloYReiniciadoNoRepiteYElExitoSiguienteRecupera() {
		caidoPorFallo();

		JobTask task = arranque();
		pasadaEn(task, "2027-06-10T02:20:00+02:00");
		assertThat(notifier.attempts).containsExactly(FALLO);

		successAt("2027-06-10T02:30:00+02:00");
		pasadaEn(task, "2027-06-10T02:31:00+02:00");

		assertThat(notifier.delivered).containsExactly(FALLO, VERDE);
	}

	@ParameterizedTest
	@ValueSource(booleans = {false, true})
	void unaAlertaDeFalloRechazadaSeReintentaYSaleUnaVez(boolean restart) {
		notifier.failing = true;
		JobTask task = caidoPorFallo();
		assertThat(row()).isEqualTo(down(FALLO, null));

		notifier.failing = false;
		if (restart) {
			task = arranque();
		}
		pasadaEn(task, "2027-06-10T02:20:00+02:00");
		task.run();

		assertThat(notifier.delivered).containsExactly(FALLO);
		assertThat(row()).isEqualTo(down(null, null));
	}

	@Test
	void elFalloDeOtroTrabajoNoAfecta() {
		JobTask task = vigilado();
		failAt("otro", "2027-06-10T02:00:00+02:00");
		pasadaEn(task, "2027-06-10T02:01:00+02:00");
		assertThat(notifier.attempts).isEmpty();

		failAt("2027-06-10T02:10:00+02:00");
		pasadaEn(task, "2027-06-10T02:11:00+02:00");

		assertThat(notifier.delivered).containsExactly(FALLO);
	}

	@Test
	void trasRetirarYReponerSoloCuentaElFalloPosterior() {
		vigilado();
		failAt("2027-06-10T01:00:00+02:00");
		watchStore().retireMissing(List.of());

		go(at("2027-06-10T02:00:00+02:00"));
		JobTask task = vigilado();
		assertThat(notifier.attempts).isEmpty();

		failAt("2027-06-10T02:10:00+02:00");
		pasadaEn(task, "2027-06-10T02:11:00+02:00");

		assertThat(notifier.delivered).containsExactly(FALLO);
	}

	@Test
	void unFalloFechadoEnElFuturoAvisaUnaVezSeDescartaYPermiteRecuperarse() {
		JobTask task = vigilado();
		failAt("2027-07-01T02:10:00+02:00");

		pasadaEn(task, "2027-06-10T01:00:00+02:00");
		task.run();
		assertThat(notifier.delivered).containsExactly(fallo("01/07/2027 02:10"));
		assertThat(new JdbcTemplate(database.owner()).queryForObject("SELECT count(*) FROM job_run_discarded",
				Integer.class)).isEqualTo(1);

		successAt("2027-06-10T02:00:00+02:00");
		pasadaEn(task, "2027-06-10T02:00:00+02:00");
		successAt("2027-07-01T01:00:00+02:00");
		pasadaEn(task, "2027-07-01T01:00:00+02:00");
		pasadaEn(task, "2027-07-01T02:10:00+02:00");
		pasadaEn(arranque(), "2027-07-01T02:11:00+02:00");

		assertThat(notifier.delivered).containsExactly(fallo("01/07/2027 02:10"), VERDE);
		assertThat(row().status()).isEqualTo(ServiceStatus.UP);
	}
}
