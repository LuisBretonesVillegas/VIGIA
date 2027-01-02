package dev.luisbretones.vigia.regression;

import java.time.Duration;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import dev.luisbretones.vigia.support.HyperBackupNight;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Un reloj del NAS atrasado perdía en silencio un error de Hyper Backup, si
 * llegaba tarde o si se había perdido la respuesta del aviso anterior.
 */
class HyperBackupClockLosesNoAlertTest extends HyperBackupNight {

	// "ahora menos 10 minutos" más el atraso pasaba de 15: un 422 en cada pasada
	@ParameterizedTest
	@ValueSource(strings = {"PT4M", "PT-6M", "PT-10M", "PT-14M"})
	void unFalloTardioEntraConElRelojAtrasado(Duration wrong) throws Exception {
		skew = wrong;
		pass(GOOD, 0);
		stopVigia();
		pass(BAD_INTEGRITY, NOT_REPORTED);
		quiet(Duration.ofMinutes(20), NOT_REPORTED);

		startVigia();
		pass("", 0);
		pass(STARTED + GOOD, 0);

		assertThat(counted()).containsExactly("SUCCESS", "FAIL", "SUCCESS");
		onlyAlerts("🔴", "🟢");
	}

	// Vigía lo había aceptado, pero el script no lo sabía
	@ParameterizedTest
	@CsvSource({"PT0S,PT-10M", "PT4M,PT-4M", "PT5M,PT-14M"})
	void unErrorCuentaAunqueSePerdieraLaRespuestaDelExito(Duration before, Duration after) throws Exception {
		skew = before;
		nas.loseAnswers(true);
		pass(GOOD, NOT_REPORTED);
		nas.loseAnswers(false);

		skew = after;
		pass(BAD_INTEGRITY, 0);

		assertThat(counted()).containsExactly("SUCCESS", "FAIL");
		onlyAlerts("🔴");
	}

	// la repetición llevaba una hora menor que la que Vigía había guardado
	@Test
	void unErrorCuentaAunqueElExitoSeRepitieraConElRelojAtrasado() throws Exception {
		skew = Duration.ofMinutes(4);
		nas.loseAnswers(true);
		pass(GOOD, NOT_REPORTED);
		nas.loseAnswers(false);
		skew = Duration.ofMinutes(-9);
		pass("", 0);

		pass(BAD_INTEGRITY, 0);

		assertThat(counted()).containsExactly("SUCCESS", "FAIL");
		onlyAlerts("🔴");
	}

	@Test
	void unErrorCuentaAunqueElExitoSinRespuestaSeOlvidePorUnReinicio() throws Exception {
		nas.loseAnswers(true);
		pass(GOOD, NOT_REPORTED);
		nas.loseAnswers(false);
		nas.reboot();
		skew = Duration.ofMinutes(-14);
		pass("", 0);

		pass(BAD_INTEGRITY, 0);

		onlyAlerts("🔴");
	}

	@Test
	void unaCopiaBuenaRecuperaAunqueSePerdieraLaRespuestaDelFallo() throws Exception {
		nas.loseAnswers(true);
		pass(FAILED, NOT_REPORTED);
		nas.loseAnswers(false);

		skew = Duration.ofMinutes(-10);
		pass(GOOD, 0);

		assertThat(counted()).containsExactly("FAIL", "SUCCESS");
		onlyAlerts("🔴", "🟢");
	}

	// una hora que Vigía ha rechazado no puede empujar los avisos siguientes
	@Test
	void unaHoraRechazadaNoAdelantaElAvisoSiguiente() throws Exception {
		skew = Duration.ofMinutes(15);
		pass(FAILED, NOT_REPORTED);

		skew = Duration.ZERO;
		pass(GOOD, 0);

		assertThat(counted()).containsExactly("SUCCESS");
	}

	// con Vigía caída no se sabe si esa hora se aceptó: no frena al mismo aviso
	@Test
	void unExitoConElRelojAdelantadoYVigiaCaidaEntraAlCorregirse() throws Exception {
		stopVigia();
		skew = Duration.ofMinutes(19);
		pass(GOOD, NOT_REPORTED);

		startVigia();
		skew = Duration.ZERO;
		pass("", 0);

		assertThat(counted()).containsExactly("SUCCESS");
	}

	// una hora absurda sin respuesta no puede dejar sin efecto la protección
	@Test
	void unaHoraAbsurdaSinRespuestaNoAnulaLaProteccion() throws Exception {
		stopVigia();
		skew = Duration.ofDays(4000);
		pass(GOOD, NOT_REPORTED);
		startVigia();
		skew = Duration.ofMinutes(4);
		pass("", 0);

		skew = Duration.ofMinutes(-4);
		pass(BAD_INTEGRITY, 0);

		onlyAlerts("🔴");
	}
}
