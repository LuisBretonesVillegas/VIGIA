package dev.luisbretones.vigia.scheduler;

import java.time.Duration;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.jdbc.core.JdbcTemplate;

import dev.luisbretones.vigia.job.JobDefinition;
import dev.luisbretones.vigia.job.JobSchedule;
import dev.luisbretones.vigia.job.RunOutcome;
import dev.luisbretones.vigia.persistence.JdbcRunStore;
import dev.luisbretones.vigia.state.ServiceStatus;
import dev.luisbretones.vigia.support.MutableClock;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Ejecuciones atascadas, y que un inicio no oculte ninguna alerta. Plazo a las
 * 08:00 y una hora de máximo.
 */
class JobTaskStuckTest extends JobTaskFixture {

	private static final JobDefinition COPIA = new JobDefinition(ID,
			JobSchedule.parse("0 2 * * *", Duration.ofHours(6)), Duration.ofHours(1));
	private static final JobDefinition SIN_MAXIMO = new JobDefinition(ID, COPIA.schedule());
	private static final UUID A = new UUID(1, 1);
	private static final UUID B = new UUID(1, 2);
	private static final String DIA = "2027-06-10T";
	private static final String VENCIDO = caida("10/06/2027 08:00");

	private static String atasco(String start, String limit) {
		return "🔴 " + ID + ": ha empezado y no ha terminado a tiempo. Empezó: 10/06/2027 " + start
				+ ". Límite: 10/06/2027 " + limit;
	}

	private JdbcRunStore storeAt(String time) {
		return new JdbcRunStore(database.app(), new MutableClock(at(DIA + time + "+02:00"), ZoneOffset.UTC));
	}

	private void startAt(String time, UUID run) {
		storeAt(time).saveStart(ID, run);
	}

	private void endAt(String time, UUID run, RunOutcome outcome) {
		storeAt(time).save(ID, run, outcome);
	}

	private void pass(JobTask task, String time) {
		pasadaEn(task, DIA + time + "+02:00");
	}

	private JobTask watching(JobDefinition job) {
		JobTask task = arranque(job);
		task.run();
		return task;
	}

	// --- el atasco ---

	@Test
	void justoAntesDelMaximoNadaYEnElMaximoUnaSolaAlerta() {
		JobTask task = watching(COPIA);
		startAt("02:10:00", A);
		go(at(DIA + "03:10:00+02:00").minusNanos(1));
		task.run();
		assertThat(notifier.attempts).isEmpty();

		pass(task, "03:10:00");
		pass(task, "03:11:00");
		pass(task, "07:00:00");

		assertThat(notifier.attempts).containsExactly(atasco("02:10", "03:10"));
	}

	@Test
	void atascoPlazoVencidoYFalloSonElMismoIncidente() {
		JobTask task = watching(COPIA);
		startAt("02:10:00", A);
		pass(task, "03:10:00");
		pass(task, "08:00:00");
		endAt("08:30:00", A, RunOutcome.FAIL);
		pass(task, "08:30:00");

		assertThat(notifier.attempts).hasSize(1);
		assertThat(row().status()).isEqualTo(ServiceStatus.DOWN);
	}

	@Test
	void siAcabaBienTardeSeRecupera() {
		JobTask task = watching(COPIA);
		startAt("02:10:00", A);
		pass(task, "03:10:00");

		endAt("04:00:00", A, RunOutcome.SUCCESS);
		pass(task, "04:00:00");

		assertThat(notifier.delivered).containsExactly(atasco("02:10", "03:10"), recuperado("11/06/2027 08:00"));
	}

	@Test
	void otroInicioSinExitoNoRecupera() {
		JobTask task = watching(COPIA);
		startAt("02:10:00", A);
		pass(task, "03:10:00");

		startAt("04:00:00", B);
		pass(task, "04:00:00");
		pass(task, "05:30:00");
		assertThat(notifier.attempts).containsExactly(atasco("02:10", "03:10"));
		assertThat(row().status()).isEqualTo(ServiceStatus.DOWN);

		endAt("05:40:00", B, RunOutcome.SUCCESS);
		pass(task, "05:40:00");
		assertThat(notifier.delivered).hasSize(2).last().isEqualTo(recuperado("11/06/2027 08:00"));
	}

	@Test
	void deDosIniciosSeguidosCuentaElUltimo() {
		JobTask task = watching(COPIA);
		startAt("02:10:00", A);
		startAt("02:50:00", B);

		pass(task, "03:49:59");
		assertThat(notifier.attempts).isEmpty();
		pass(task, "03:50:00");

		assertThat(notifier.attempts).containsExactly(atasco("02:50", "03:50"));
	}

	@ParameterizedTest
	@ValueSource(booleans = {false, true})
	void terminadaATiempoNoHayAtascoAunqueElInicioLlegueDespues(boolean startArrivesLate) {
		JobTask task = watching(COPIA);
		if (!startArrivesLate) {
			startAt("02:10:00", A);
		}
		endAt("02:30:00", A, RunOutcome.SUCCESS);
		if (startArrivesLate) {
			startAt("02:35:00", A);
		}

		pass(task, "07:00:00");

		assertThat(notifier.attempts).isEmpty();
	}

	@Test
	void unReinicioAMitadNoPierdeNiRepiteLaAlerta() {
		watching(COPIA);
		startAt("02:10:00", A);
		pass(arranque(COPIA), "02:30:00");

		// venció con Vigía parada
		pass(arranque(COPIA), "05:00:00");
		pass(arranque(COPIA), "05:10:00");

		assertThat(notifier.attempts).containsExactly(atasco("02:10", "03:10"));
	}

	@Test
	void sinMaximoUnInicioNoAvisaPeroElPlazoSi() {
		JobTask task = watching(SIN_MAXIMO);
		startAt("02:10:00", A);

		pass(task, "07:59:59");
		assertThat(notifier.attempts).isEmpty();
		pass(task, "08:00:00");

		assertThat(notifier.attempts).containsExactly(VENCIDO);
	}

	// --- un inicio no oculta ninguna alerta ---

	@ParameterizedTest
	@ValueSource(strings = {"02:00:00", "07:30:00", "07:59:59"})
	void conUnaEjecucionAbiertaElPlazoVenceALaMismaHora(String start) {
		JobDefinition larga = new JobDefinition(ID, COPIA.schedule(), Duration.ofHours(20));
		JobTask task = watching(larga);
		startAt(start, A);
		pass(task, "07:59:59");
		assertThat(notifier.attempts).isEmpty();

		pass(task, "08:00:00");

		assertThat(notifier.attempts).containsExactly(VENCIDO);
	}

	@Test
	void muchosIniciosSeguidosNoAplazanElPlazo() {
		JobTask task = watching(COPIA);
		List<String> starts = List.of("02:00:00", "02:50:00", "03:40:00", "04:30:00", "05:20:00", "06:10:00",
				"07:00:00", "07:50:00");
		for (int i = 0; i < starts.size(); i++) {
			startAt(starts.get(i), new UUID(2, i));
			pass(task, starts.get(i));
		}
		assertThat(notifier.attempts).isEmpty();

		pass(task, "08:00:00");

		assertThat(notifier.attempts).containsExactly(VENCIDO);
	}

	@ParameterizedTest
	@ValueSource(booleans = {false, true})
	void unInicioPosteriorNoOcultaUnFallo(boolean sameRun) {
		JobTask task = watching(COPIA);
		startAt("02:10:00", A);
		endAt("02:20:00", A, RunOutcome.FAIL);
		startAt("02:20:10", sameRun ? A : B);

		pass(task, "02:21:00");

		assertThat(notifier.attempts).containsExactly(fallo("10/06/2027 02:20"));
	}

	@Test
	void unInicioNoRecuperaAUnCaido() {
		JobTask task = watching(COPIA);
		pass(task, "08:00:00");
		startAt("08:10:00", A);

		pass(task, "08:11:00");

		assertThat(notifier.attempts).containsExactly(VENCIDO);
		assertThat(row().status()).isEqualTo(ServiceStatus.DOWN);
	}

	@ParameterizedTest
	@EnumSource(RunOutcome.class)
	void siNoSePuedenLeerLosIniciosElFalloYElPlazoAvisanIgual(RunOutcome outcome) {
		JobTask task = watching(COPIA);
		new JdbcTemplate(database.owner()).execute("REVOKE SELECT ON job_start FROM vigia_app");
		pass(task, "02:10:00");
		assertThat(task.lastReadSucceeded()).as("no se sabe si está atascado: no cuenta como comprobado").isFalse();
		assertThat(notifier.attempts).isEmpty();

		if (outcome == RunOutcome.FAIL) {
			endAt("02:20:00", A, RunOutcome.FAIL);
			pass(task, "02:21:00");
			assertThat(notifier.attempts).containsExactly(fallo("10/06/2027 02:20"));
		} else {
			pass(task, "08:00:00");
			assertThat(notifier.attempts).containsExactly(VENCIDO);
		}
	}

	// si no, el segundo fallo caería en el incidente anterior y no avisaría
	@Test
	void siNoSePuedenLeerLosIniciosUnCaidoSeRecuperaYElFalloSiguienteAvisa() {
		JobTask task = watching(COPIA);
		endAt("02:20:00", A, RunOutcome.FAIL);
		pass(task, "02:21:00");
		new JdbcTemplate(database.owner()).execute("REVOKE SELECT ON job_start FROM vigia_app");

		endAt("02:30:00", B, RunOutcome.SUCCESS);
		pass(task, "02:31:00");
		assertThat(task.lastReadSucceeded()).isFalse();
		endAt("02:40:00", new UUID(1, 3), RunOutcome.FAIL);
		pass(task, "02:41:00");

		assertThat(notifier.delivered).containsExactly(fallo("10/06/2027 02:20"), recuperado("11/06/2027 08:00"),
				fallo("10/06/2027 02:40"));
	}

	@Test
	void sinMaximoNiSiquieraSeLeenLosInicios() {
		new JdbcTemplate(database.owner()).execute("REVOKE SELECT ON job_start FROM vigia_app");

		assertThat(watching(SIN_MAXIMO).lastReadSucceeded()).isTrue();
	}

	@Test
	void unInicioDeOtraEpocaDeVigilanciaNoCuenta() {
		watching(COPIA);
		startAt("00:30:00", A);
		go(at(DIA + "00:40:00+02:00"));
		watchStore().retireMissing(List.of());
		pass(arranque(COPIA), "00:50:00");

		pass(arranque(COPIA), "03:00:00");

		assertThat(notifier.attempts).isEmpty();
	}
}
