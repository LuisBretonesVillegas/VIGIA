package dev.luisbretones.vigia.regression;

import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.format.TextStyle;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import dev.luisbretones.vigia.job.JobSchedule;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Spring cuenta la semana de lunes (1) a domingo (7) y cron, de domingo (0) a
 * domingo (7): un paso como {@code *}{@code /2} esperaba el trabajo otros días
 * y daba alertas falsas.
 */
class CronDayOfWeekTest {

	@ParameterizedTest
	@CsvSource(delimiter = '|', value = {"*/2 | Sun Tue Thu Sat", "*/3 | Sun Wed Sat", "*/5 | Sun Fri", "*/7 | Sun",
			"7-7 | Sun", "0-7 | Sun Mon Tue Wed Thu Fri Sat", "1-7/2 | Sun Mon Wed Fri", "0-6/2 | Sun Tue Thu Sat",
			"5-7 | Sun Fri Sat", "1-5 | Mon Tue Wed Thu Fri", "0,7 | Sun", "1,*/3 | Sun Mon Wed Sat"})
	void losDiasDeLaSemanaSonLosDeCron(String dayOfWeek, String expected) {
		JobSchedule schedule = JobSchedule.parse("0 3 * * " + dayOfWeek, Duration.ZERO);
		// sábado 2027-06-12 por la tarde: la semana que sigue va de domingo a sábado
		Instant from = OffsetDateTime.parse("2027-06-12T12:00:00+02:00").toInstant();
		Instant end = from.plus(Duration.ofDays(7));

		List<String> days = new ArrayList<>();
		for (Instant next = schedule.deadlineAfter(from); next.isBefore(end); next = schedule.deadlineAfter(next)) {
			days.add(next.atZone(ZoneId.of("Europe/Madrid")).getDayOfWeek().getDisplayName(TextStyle.SHORT,
					Locale.ENGLISH));
		}

		assertThat(String.join(" ", days)).isEqualTo(expected);
	}

	@ParameterizedTest
	@ValueSource(strings = {"7-2", "1,7-2", "6-1", "0-8", "8", "*/0"})
	void unRangoAlRevesOFueraDeLaSemanaSeRechaza(String dayOfWeek) {
		assertThatThrownBy(() -> JobSchedule.parse("0 3 * * " + dayOfWeek, Duration.ZERO))
				.isInstanceOf(IllegalArgumentException.class);
	}

	/** Un paso enorme desbordaba el contador de Spring y cambiaba la hora. */
	@ParameterizedTest
	@ValueSource(strings = {"30-40/2147483647 3 * * *", "0 3 * * 1-7/2147483647", "100 3 * * *"})
	void unNumeroDeMasDeDosCifrasSeRechaza(String cron) {
		assertThatThrownBy(() -> JobSchedule.parse(cron, Duration.ZERO)).isInstanceOf(IllegalArgumentException.class);
	}
}
