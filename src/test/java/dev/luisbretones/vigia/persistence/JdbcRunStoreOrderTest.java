package dev.luisbretones.vigia.persistence;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.UUID;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.jdbc.core.JdbcTemplate;

import dev.luisbretones.vigia.job.RunOutcome;
import dev.luisbretones.vigia.job.SaveResult;
import dev.luisbretones.vigia.support.TestPostgres;

import static dev.luisbretones.vigia.job.RunOutcome.FAIL;
import static dev.luisbretones.vigia.job.RunOutcome.SUCCESS;
import static org.assertj.core.api.Assertions.assertThat;

/** Un aviso que llega tarde no tapa a otro que terminó después que él. */
@ExtendWith(OutputCaptureExtension.class)
class JdbcRunStoreOrderTest {

	private static final Instant NOW = Instant.parse("2027-06-10T00:20:00Z");

	private TestPostgres database;
	private long runs;

	@BeforeEach
	void crearBase() {
		database = TestPostgres.migratedDatabase();
	}

	/** Segundos desde NOW: cuándo llega a Vigía y cuándo dice que terminó. */
	private UUID save(String jobId, RunOutcome outcome, long received, long finished) {
		UUID run = new UUID(0, ++runs);
		assertThat(at(received).save(jobId, run, outcome, NOW.plusSeconds(finished))).isEqualTo(SaveResult.NEW);
		return run;
	}

	private JdbcRunStore at(long received) {
		return new JdbcRunStore(database.app(), Clock.fixed(NOW.plusSeconds(received), ZoneOffset.UTC));
	}

	@Test
	void unExitoAnteriorAUnFalloNoCuentaAunqueLlegueDespues() {
		save("dump", FAIL, 100, 100);
		save("dump", SUCCESS, 200, 50);

		assertThat(at(300).lastSuccess("dump")).isEmpty();
		assertThat(at(300).lastFailure("dump")).contains(NOW.plusSeconds(100));
	}

	// si no, una alerta podría faltar sin dejar rastro
	@Test
	void elQueNoCuentaQuedaEnElLogYElQueCuentaNo(CapturedOutput output) {
		save("dump", FAIL, 100, 100);
		save("dump", SUCCESS, 101, 101);
		assertThat(output.getAll()).doesNotContain("fuera de orden");

		save("dump", FAIL, 200, 50);

		assertThat(output.getAll().lines().filter(l -> l.contains("fuera de orden"))).singleElement().asString()
				.contains("WARN", "dump", "FAIL");
	}

	@Test
	void unExitoPosteriorAlFalloCuenta() {
		save("dump", FAIL, 100, 100);
		save("dump", SUCCESS, 101, 101);

		assertThat(at(300).lastSuccess("dump")).contains(NOW.plusSeconds(101));
	}

	// el reloj de la copia va adelantado o atrasado respecto al de Vigía
	@ParameterizedTest
	@CsvSource({"-600", "-5", "5", "290"})
	void soloSeComparanHorasDelMismoReloj(long skew) {
		save("dump", FAIL, 100, 100 + skew);
		save("dump", SUCCESS, 102, 102 + skew);

		assertThat(at(300).lastSuccess("dump")).contains(NOW.plusSeconds(102));
	}

	@Test
	void conLaMismaHoraMandaElFalloLlegueAntesODespues() {
		save("antes", FAIL, 100, 100);
		save("antes", SUCCESS, 101, 100);
		save("despues", SUCCESS, 100, 100);
		save("despues", FAIL, 101, 100);

		assertThat(at(300).lastSuccess("antes")).isEmpty();
		assertThat(at(300).lastFailure("despues")).contains(NOW.plusSeconds(101));
	}

	@Test
	void unFalloAnteriorAUnExitoYaGuardadoNoCuenta() {
		save("dump", SUCCESS, 100, 100);
		save("dump", FAIL, 200, 50);

		assertThat(at(300).lastFailure("dump")).isEmpty();
		assertThat(at(300).lastSuccess("dump")).contains(NOW.plusSeconds(100));
	}

	@Test
	void unFalloYaDescartadoNoFrenaALosExitos() {
		// los dos relojes iban una hora adelantados y se han corregido
		save("dump", FAIL, 3600, 3600);
		assertThat(at(0).discardFutureFailures("dump", NOW)).isEqualTo(1);

		save("dump", SUCCESS, 60, 60);

		assertThat(at(300).lastSuccess("dump")).contains(NOW.plusSeconds(60));
	}

	@Test
	void unTrabajoNoAfectaAOtro() {
		save("otro", FAIL, 100, 100);
		save("dump", SUCCESS, 200, 50);

		assertThat(at(300).lastSuccess("dump")).contains(NOW.plusSeconds(200));
	}

	@Test
	void repetirUnAvisoQueNoCuentaSigueSiendoUnaRepeticion() {
		save("dump", FAIL, 100, 100);
		UUID old = save("dump", SUCCESS, 200, 50);

		assertThat(at(210).save("dump", old, SUCCESS, NOW.plusSeconds(50))).isEqualTo(SaveResult.REPEATED_SAME);
		assertThat(at(210).save("dump", old, FAIL, NOW.plusSeconds(50))).isEqualTo(SaveResult.REPEATED_DIFFERENT);
		assertThat(at(300).lastSuccess("dump")).isEmpty();
	}

	@Test
	void unaBaseEnV7ConservaSusEjecucionesSinHoraDeFin() {
		TestPostgres old = TestPostgres.emptyDatabase();
		Flyway.configure().dataSource(old.owner()).target("7").load().migrate();
		new JdbcTemplate(old.app()).update("INSERT INTO job_run (job_id, run_id, outcome, received_at)"
				+ " VALUES ('dump', gen_random_uuid(), 'FAIL', '2027-06-10T00:00:00Z')");

		assertThat(old.migrate()).isEqualTo(4);

		JdbcRunStore store = new JdbcRunStore(old.app(), Clock.fixed(NOW, ZoneOffset.UTC));
		assertThat(store.lastFailure("dump")).contains(Instant.parse("2027-06-10T00:00:00Z"));
		assertThat(store.save("dump", new UUID(0, 1), SUCCESS, NOW)).isEqualTo(SaveResult.NEW);
		assertThat(store.lastSuccess("dump")).contains(NOW);
	}

	// solo un resultado distinto puede adelantarlo: si no, faltaría un éxito bueno
	@Test
	void dosExitosSeguidosCuentanAunqueElRelojDeLaCopiaSeHayaAtrasado() {
		save("dump", SUCCESS, 100, 100);
		save("dump", SUCCESS, 200, 50);

		assertThat(at(300).lastSuccess("dump")).contains(NOW.plusSeconds(200));
	}

	// el run_id solo es único dentro de su trabajo
	@Test
	void unDescarteDeOtroTrabajoConElMismoRunIdNoQuitaElFallo() {
		UUID shared = new UUID(7, 7);
		at(100).save("otro", new UUID(7, 1), FAIL, NOW.plusSeconds(100));
		at(110).save("otro", shared, SUCCESS, NOW.plusSeconds(50));
		at(120).save("dump", shared, FAIL, NOW.plusSeconds(120));

		save("dump", SUCCESS, 200, 60);

		assertThat(at(300).lastSuccess("dump")).isEmpty();
	}
}
