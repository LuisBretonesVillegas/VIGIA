package dev.luisbretones.vigia.regression;

import java.time.Duration;

import org.junit.jupiter.api.Test;

import dev.luisbretones.vigia.support.HyperBackupNight;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * La hora de un aviso sin respuesta: se recuerda aunque el aviso se abandone, y
 * se olvida si era absurda y Vigía acepta otra.
 */
class HyperBackupUnansweredHourTest extends HyperBackupNight {

	@Test
	void unaHoraAbsurdaSeOlvidaCuandoVigiaAceptaOtra() throws Exception {
		stopVigia();
		skew = Duration.ofDays(4000);
		pass(GOOD, NOT_REPORTED);
		startVigia();
		skew = Duration.ofMinutes(4);
		pass("", 0);

		// -9: la hora del error es anterior a la del éxito aceptado
		skew = Duration.ofMinutes(-9);
		pass(BAD_INTEGRITY, 0);

		assertThat(counted()).containsExactly("SUCCESS", "FAIL");
		onlyAlerts("🔴");
	}

	@Test
	void laHoraDeUnExitoAbandonadoSeRecuerda() throws Exception {
		skew = Duration.ofMinutes(4);
		nas.loseAnswers(true);
		pass(GOOD, NOT_REPORTED);
		quiet(Duration.ofMinutes(15), NOT_REPORTED);
		nas.loseAnswers(false);

		skew = Duration.ofMinutes(-14);
		pass(BAD_INTEGRITY, 0);

		assertThat(counted()).containsExactly("SUCCESS", "FAIL");
		onlyAlerts("🔴");
	}
}
