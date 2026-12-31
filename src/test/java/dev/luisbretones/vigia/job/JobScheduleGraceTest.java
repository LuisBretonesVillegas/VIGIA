package dev.luisbretones.vigia.job;

import java.time.Duration;
import java.time.Instant;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** El máximo de tolerancia: uno enorme equivale a no alertar nunca. */
class JobScheduleGraceTest {

	@Test
	void sieteDiasExactosSeAceptanYSeSuman() {
		Instant success = Instant.parse("2027-06-10T00:20:00Z");

		assertThat(JobSchedule.parse("0 2 * * *", Duration.ofDays(7)).deadlineAfter(success))
				.isEqualTo(Instant.parse("2027-06-18T00:00:00Z"));
	}

	@ParameterizedTest
	@ValueSource(strings = {"PT168H0.000000001S", "PT168H1S", "P8D", "P365D", "P1000000000D"})
	void masDeSieteDiasSeRechaza(String grace) {
		assertThatThrownBy(() -> JobSchedule.parse("0 2 * * *", Duration.parse(grace)))
				.isInstanceOf(IllegalArgumentException.class).hasMessageMatching("(?s).*\\S.*");
	}

	@Test
	void laDuracionMasGrandePosibleSeRechaza() {
		assertThatThrownBy(() -> JobSchedule.parse("0 2 * * *", Duration.ofSeconds(Long.MAX_VALUE)))
				.isInstanceOf(IllegalArgumentException.class);
		assertThatThrownBy(() -> JobSchedule.parse("0 2 * * *", Duration.ofSeconds(Long.MAX_VALUE, 999_999_999)))
				.isInstanceOf(IllegalArgumentException.class);
	}
}
