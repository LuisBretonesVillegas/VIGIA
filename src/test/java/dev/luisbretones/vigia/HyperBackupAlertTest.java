package dev.luisbretones.vigia;

import java.nio.file.Files;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import dev.luisbretones.vigia.persistence.JdbcRunStore;
import dev.luisbretones.vigia.support.HyperBackupNight;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/** El script de Hyper Backup contra una Vigía de verdad. */
class HyperBackupAlertTest extends HyperBackupNight {

	// --- lo normal ---

	@Test
	void unaNocheMalaDaUnaAlertaYLaBuenaSiguienteLaRecupera() throws Exception {
		pass(EXCEPTION, 0);
		pass(FAILED, 0);
		onlyAlerts("🔴");

		pass(STARTED + GOOD, 0);

		onlyAlerts("🔴", "🟢");
	}

	// --- el final cae donde no se puede saber si es nuevo ---

	@ParameterizedTest
	@CsvSource({"reinicio,false", "rotado,false", "truncado,false", "parado,false", "reinicio,true", "rotado,true",
			"truncado,true", "parado,true"})
	void unFinalQueSePierdeLoCubreElPlazoConUnaSolaAlerta(String what, boolean good) throws Exception {
		nas.append(good ? GOOD : FAILED);
		switch (what) {
			case "reinicio" -> nas.reboot();
			case "rotado" -> {
				Files.move(nas.log, tempDir.resolve("synobackup.log.1"));
				nas.append(STARTED);
			}
			case "truncado" -> Files.writeString(nas.log, good ? GOOD : FAILED);
			case "parado" -> time(Duration.ofMinutes(10));
			default -> throw new IllegalArgumentException(what);
		}
		pass("", 0);
		assertThat(counted()).isEmpty();

		// vigilado desde las 03:40: el plazo es el de la noche siguiente, a las 15:30
		time(Duration.ofHours(35));
		pass("", 0);
		assertThat(notifier.delivered).isEmpty();
		time(Duration.ofHours(1));
		pass("", 0);
		pass("", 0);
		onlyAlerts("🔴");

		pass(STARTED + GOOD, 0);
		onlyAlerts("🔴", "🟢");
	}

	@Test
	void unErrorAMediasAvisaUnaVezCuandoSeCompleta() throws Exception {
		pass(FAILED.substring(0, 30), 0);
		assertThat(counted()).isEmpty();

		pass(FAILED.substring(30), 0);
		pass("", 0);

		assertThat(counted()).containsExactly("FAIL");
		onlyAlerts("🔴");
	}

	// --- saltos de reloj ---

	@ParameterizedTest
	@CsvSource({"PT10M,true", "PT-20M,true", "PT-236688H,true", "PT10M,false", "PT-20M,false", "PT-236688H,false"})
	void conElRelojMalDa422YAlCorregirseEntra(Duration wrong, boolean good) throws Exception {
		skew = wrong;
		assertThat(pass(good ? GOOD : FAILED, NOT_REPORTED).output()).contains("422");
		assertThat(counted()).isEmpty();

		skew = Duration.ZERO;
		pass("", 0);
		pass("", 0);

		assertThat(counted()).containsExactly(good ? "SUCCESS" : "FAIL");
	}

	@ParameterizedTest
	@ValueSource(strings = {"PT4M", "PT-14M"})
	void unRelojUnPocoMalNoImporta(Duration wrong) throws Exception {
		skew = wrong;

		pass(FAILED, 0);
		pass(GOOD, 0);

		assertThat(counted()).containsExactly("FAIL", "SUCCESS");
		onlyAlerts("🔴", "🟢");
	}

	@ParameterizedTest
	@CsvSource({"PT4M,PT-4M", "PT5M,PT-14M", "PT0S,PT-10M"})
	void unErrorTrasUnExitoCuentaAunqueElRelojSeAtrase(Duration before, Duration after) throws Exception {
		skew = before;
		pass(GOOD, 0);

		skew = after;
		pass(BAD_INTEGRITY, 0);

		assertThat(counted()).containsExactly("SUCCESS", "FAIL");
		onlyAlerts("🔴");
	}

	@Test
	void unaCopiaBuenaRecuperaAunqueElRelojSeAtraseTrasElFallo() throws Exception {
		skew = Duration.ofMinutes(4);
		pass(FAILED, 0);

		skew = Duration.ofMinutes(-4);
		pass(GOOD, 0);

		onlyAlerts("🔴", "🟢");
	}

	@Test
	void elAtrasoConReinicioTampocoEscondeElError() throws Exception {
		skew = Duration.ofMinutes(4);
		pass(GOOD, 0);
		nas.reboot();
		skew = Duration.ofMinutes(-10);
		pass("", 0);

		pass(BAD_INTEGRITY, 0);

		onlyAlerts("🔴");
	}

	// si Vigía aceptó una hora mala por tener mal su propio reloj, no se arrastra
	@Test
	void unaHoraMuyFuturaYaAceptadaNoBloqueaLosAvisosSiguientes() throws Exception {
		clock.advance(Duration.ofDays(400));
		skew = Duration.ZERO;
		pass(GOOD, 0);
		clock.advance(Duration.ofDays(-400));

		pass(GOOD, 0);

		// la futura la descarta Vigía en su pasada
		assertThat(new JdbcRunStore(database.app(), clock).lastSuccess(ID)).contains(clock.instant());
	}

	// uno de sus intentos se aceptó sin que el script lo supiera
	@Test
	void unErrorTrasUnExitoAbandonadoCuentaAunqueElRelojSeAtrase() throws Exception {
		skew = Duration.ofMinutes(14);
		nas.loseAnswers(true);
		pass(GOOD, NOT_REPORTED);
		quiet(Duration.ofMinutes(15), NOT_REPORTED);
		nas.loseAnswers(false);

		skew = Duration.ofMinutes(-14);
		pass(BAD_INTEGRITY, 0);

		assertThat(counted()).containsExactly("SUCCESS", "FAIL");
		onlyAlerts("🔴");
	}

	// --- Vigía caída ---

	@Test
	void unExitoEsperaAQueVuelvaVigiaYCuentaUnaVez() throws Exception {
		stopVigia();
		pass(GOOD, NOT_REPORTED);
		pass("", NOT_REPORTED);

		startVigia();
		pass("", 0);
		pass("", 0);

		assertThat(counted()).containsExactly("SUCCESS");
		assertThat(notifier.delivered).isEmpty();
	}

	@Test
	void unExitoViejoNoEntraAunqueVuelvaVigia() throws Exception {
		stopVigia();
		pass(GOOD, NOT_REPORTED);
		quiet(Duration.ofMinutes(15), NOT_REPORTED);

		startVigia();
		quiet(Duration.ofMinutes(30), 0);

		assertThat(counted()).isEmpty();
	}

	@Test
	void unFalloSigueIntentandoloHastaQueVuelveVigia() throws Exception {
		pass(GOOD, 0);
		stopVigia();
		pass(BAD_INTEGRITY, NOT_REPORTED);
		quiet(Duration.ofHours(2), NOT_REPORTED);

		startVigia();
		pass("", 0);
		pass("", 0);

		assertThat(counted()).containsExactly("SUCCESS", "FAIL");
		onlyAlerts("🔴");

		pass(STARTED + GOOD, 0);
		onlyAlerts("🔴", "🟢");
	}

	@Test
	void unFalloAtrasadoNoTapaElExitoPosterior() throws Exception {
		stopVigia();
		pass(FAILED, NOT_REPORTED);
		quiet(Duration.ofMinutes(30), NOT_REPORTED);
		pass(GOOD, NOT_REPORTED);

		startVigia();
		quiet(Duration.ofMinutes(30), 0);

		assertThat(counted()).containsExactly("SUCCESS");
		assertThat(notifier.delivered).isEmpty();
	}

	// el éxito puede estar en las líneas que no se han leído: el fallo ya no vale
	@ParameterizedTest
	@ValueSource(strings = {"parado", "rotado", "reinicio"})
	void unFalloAtrasadoSeOlvidaSiPudoHaberUnExitoSinVer(String what) throws Exception {
		stopVigia();
		pass(FAILED, NOT_REPORTED);
		quiet(Duration.ofMinutes(20), NOT_REPORTED);
		nas.append(GOOD);
		switch (what) {
			case "parado" -> time(Duration.ofMinutes(10));
			case "reinicio" -> nas.reboot();
			default -> {
				Files.move(nas.log, tempDir.resolve("synobackup.log.1"));
				nas.append(STARTED);
			}
		}

		startVigia();
		pass("", 0);

		assertThat(counted()).isEmpty();
	}

	@Test
	void unFalloAtrasadoConElRelojMalEntraAlCorregirse() throws Exception {
		skew = Duration.ofMinutes(-60);
		pass(FAILED, NOT_REPORTED);
		// la API admite 10 avisos por minuto de verdad: no caben muchos más
		quiet(Duration.ofMinutes(35), NOT_REPORTED);

		skew = Duration.ofMinutes(-4);
		pass("", 0);

		onlyAlerts("🔴");
	}

	@ParameterizedTest
	@ValueSource(booleans = {true, false})
	void siSePierdeLaRespuestaSeRepiteSinDuplicar(boolean good) throws Exception {
		nas.loseAnswers(true);
		pass(good ? GOOD : FAILED, NOT_REPORTED);
		pass("", NOT_REPORTED);
		nas.loseAnswers(false);
		pass("", 0);

		assertThat(counted()).containsExactly(good ? "SUCCESS" : "FAIL");
		assertThat(nas.calls()).hasSize(3);
	}

	@Test
	void unFalloConLaRespuestaPerdidaNoTapaElExitoPosterior() throws Exception {
		nas.loseAnswers(true);
		pass(FAILED, NOT_REPORTED);
		quiet(Duration.ofMinutes(30), NOT_REPORTED);
		nas.loseAnswers(false);

		pass(GOOD, 0);
		quiet(Duration.ofMinutes(15), 0);

		assertThat(counted()).containsExactly("FAIL", "SUCCESS");
		onlyAlerts("🔴", "🟢");
	}

	// --- dos a la vez ---

	@Test
	void dosEjecucionesALaVezAvisanUnaVez() throws Exception {
		time(Duration.ofMinutes(5));
		nas.append(FAILED);
		nas.holdSending(true);
		CompletableFuture<Integer> first = CompletableFuture.supplyAsync(() -> {
			try {
				return nas.run(ID, TASK).exit();
			} catch (Exception e) {
				throw new IllegalStateException(e);
			}
		});
		await().atMost(Duration.ofSeconds(10)).until(() -> nas.calls().size() == 1);

		assertThat(nas.run(ID, TASK).exit()).isEqualTo(BUSY);
		nas.holdSending(false);
		assertThat(first.get(30, TimeUnit.SECONDS)).isZero();
		vigiaPass();
		pass("", 0);

		assertThat(nas.calls()).hasSize(1);
		onlyAlerts("🔴");
	}
}
