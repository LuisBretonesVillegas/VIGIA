package dev.luisbretones.vigia.job;

import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.TimeZone;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Las horas van con su desfase de Madrid: +01:00 en invierno y +02:00 en
 * verano. En 2027 el reloj salta de 02:00 a 03:00 el 28 de marzo y vuelve de
 * 03:00 a 02:00 el 31 de octubre.
 */
class JobScheduleTest {

	private static final Duration DOS_HORAS = Duration.ofHours(2);

	private static Instant at(String madrid) {
		return OffsetDateTime.parse(madrid).toInstant();
	}

	/** Sin tolerancia: el plazo es la hora prevista. */
	private static Instant next(String cron, String lastSuccess) {
		return JobSchedule.parse(cron, Duration.ZERO).deadlineAfter(at(lastSuccess));
	}

	@Test
	void elPlazoEsLaSiguienteHoraPrevistaMasLaTolerancia() {
		JobSchedule schedule = JobSchedule.parse("0 2 * * *", DOS_HORAS);

		assertThat(schedule.deadlineAfter(at("2027-06-10T02:20:00+02:00"))).isEqualTo(at("2027-06-11T04:00:00+02:00"));
	}

	@Test
	void unExitoJustoALaHoraPrevistaCuentaLaSiguiente() {
		JobSchedule schedule = JobSchedule.parse("0 2 * * *", DOS_HORAS);
		Instant prevista = at("2027-06-10T02:00:00+02:00");

		assertThat(schedule.deadlineAfter(prevista)).isEqualTo(at("2027-06-11T04:00:00+02:00"));
		assertThat(schedule.deadlineAfter(prevista.plusNanos(1))).isEqualTo(at("2027-06-11T04:00:00+02:00"));
	}

	@Test
	void unExitoUnInstanteAntesCuentaEsaMismaHora() {
		JobSchedule schedule = JobSchedule.parse("0 2 * * *", DOS_HORAS);
		Instant prevista = at("2027-06-10T02:00:00+02:00");

		assertThat(schedule.deadlineAfter(prevista.minusNanos(1))).isEqualTo(at("2027-06-10T04:00:00+02:00"));
		assertThat(schedule.deadlineAfter(prevista.minusSeconds(1))).isEqualTo(at("2027-06-10T04:00:00+02:00"));
	}

	@ParameterizedTest
	@CsvSource({
			// cada hora
			"0 * * * *, 2027-06-10T02:20:00+02:00, 2027-06-10T03:00:00+02:00",
			"0 * * * *, 2027-06-10T23:00:00+02:00, 2027-06-11T00:00:00+02:00",
			// semanal: el domingo es 0 y también 7 (2027-06-13 es domingo)
			"0 3 * * 0, 2027-06-10T12:00:00+02:00, 2027-06-13T03:00:00+02:00",
			"0 3 * * 7, 2027-06-10T12:00:00+02:00, 2027-06-13T03:00:00+02:00",
			"0 3 * * 0, 2027-06-13T03:00:00+02:00, 2027-06-20T03:00:00+02:00",
			"0 3 * * 7, 2027-06-13T03:00:00+02:00, 2027-06-20T03:00:00+02:00",
			// mensual
			"0 2 1 * *, 2027-06-01T02:10:00+02:00, 2027-07-01T02:00:00+02:00",
			"0 2 1 * *, 2027-12-15T00:00:00+01:00, 2028-01-01T02:00:00+01:00",
			// 29 de febrero
			"0 2 29 2 *, 2027-03-01T00:00:00+01:00, 2028-02-29T02:00:00+01:00",
			"0 2 29 2 *, 2028-02-29T02:00:00+01:00, 2032-02-29T02:00:00+01:00"})
	void horariosHabituales(String cron, String lastSuccess, String expected) {
		assertThat(next(cron, lastSuccess)).isEqualTo(at(expected));
	}

	@ParameterizedTest
	@CsvSource(delimiter = '|', value = {
			// diario a las 02:00: antes, entre las dos y en la segunda
			"0 2 * * *   | 2027-10-30T02:10:00+02:00 | 2027-10-31T02:00:00+02:00",
			"0 2 * * *   | 2027-10-31T02:00:00+02:00 | 2027-11-01T02:00:00+01:00",
			"0 2 * * *   | 2027-10-31T02:30:00+02:00 | 2027-11-01T02:00:00+01:00",
			"0 2 * * *   | 2027-10-31T02:00:00+01:00 | 2027-11-01T02:00:00+01:00",
			"0 2 * * *   | 2027-10-31T02:10:00+01:00 | 2027-11-01T02:00:00+01:00",
			// diario a las 02:30
			"30 2 * * *  | 2027-10-30T02:40:00+02:00 | 2027-10-31T02:30:00+02:00",
			"30 2 * * *  | 2027-10-31T02:45:00+02:00 | 2027-11-01T02:30:00+01:00",
			"30 2 * * *  | 2027-10-31T02:10:00+01:00 | 2027-11-01T02:30:00+01:00",
			"30 2 * * *  | 2027-10-31T02:40:00+01:00 | 2027-11-01T02:30:00+01:00",
			// lista de minutos fijos: cada una una vez
			"0,30 2 * * * | 2027-10-31T01:00:00+02:00 | 2027-10-31T02:00:00+02:00",
			"0,30 2 * * * | 2027-10-31T02:00:00+02:00 | 2027-10-31T02:30:00+02:00",
			"0,30 2 * * * | 2027-10-31T02:30:00+02:00 | 2027-11-01T02:00:00+01:00",
			"0,30 2 * * * | 2027-10-31T02:10:00+01:00 | 2027-11-01T02:00:00+01:00",
			// rango de horas fijas: la 02:00 una vez y sigue a las 03:00
			"0 1-5 * * * | 2027-10-31T01:00:00+02:00 | 2027-10-31T02:00:00+02:00",
			"0 1-5 * * * | 2027-10-31T02:00:00+02:00 | 2027-10-31T03:00:00+01:00",
			"0 1-5 * * * | 2027-10-31T02:10:00+01:00 | 2027-10-31T03:00:00+01:00"})
	void enOctubreUnaHoraFijaSeEsperaUnaSolaVez(String cron, String lastSuccess, String expected) {
		assertThat(next(cron, lastSuccess)).isEqualTo(at(expected));
	}

	@ParameterizedTest
	@CsvSource(delimiter = '|', value = {"0 * * * *    | 2027-10-31T01:00:00+02:00 | 2027-10-31T02:00:00+02:00",
			"0 * * * *    | 2027-10-31T02:00:00+02:00 | 2027-10-31T02:00:00+01:00",
			"0 * * * *    | 2027-10-31T02:00:00+01:00 | 2027-10-31T03:00:00+01:00",
			"*/30 2 * * * | 2027-10-31T01:00:00+02:00 | 2027-10-31T02:00:00+02:00",
			"*/30 2 * * * | 2027-10-31T02:00:00+02:00 | 2027-10-31T02:30:00+02:00",
			"*/30 2 * * * | 2027-10-31T02:30:00+02:00 | 2027-10-31T02:00:00+01:00",
			"*/30 2 * * * | 2027-10-31T02:00:00+01:00 | 2027-10-31T02:30:00+01:00",
			"*/30 2 * * * | 2027-10-31T02:30:00+01:00 | 2027-11-01T02:00:00+01:00"})
	void enOctubreConAsteriscoSeEsperaEnLasDosHoras(String cron, String lastSuccess, String expected) {
		assertThat(next(cron, lastSuccess)).isEqualTo(at(expected));
	}

	@ParameterizedTest
	@CsvSource(delimiter = '|', value = {"0 2 * * *    | 2027-03-27T02:10:00+01:00 | 2027-03-28T03:00:00+02:00",
			"0 2 * * *    | 2027-03-28T01:59:59+01:00 | 2027-03-28T03:00:00+02:00",
			"0 2 * * *    | 2027-03-28T03:00:00+02:00 | 2027-03-29T02:00:00+02:00",
			"30 2 * * *   | 2027-03-27T02:40:00+01:00 | 2027-03-28T03:00:00+02:00",
			"30 2 * * *   | 2027-03-28T03:00:00+02:00 | 2027-03-29T02:30:00+02:00",
			"0,30 2 * * * | 2027-03-27T02:40:00+01:00 | 2027-03-28T03:00:00+02:00",
			"0,30 2 * * * | 2027-03-28T03:00:00+02:00 | 2027-03-29T02:00:00+02:00",
			"0 1-5 * * *  | 2027-03-28T01:00:00+01:00 | 2027-03-28T03:00:00+02:00",
			"0 1-5 * * *  | 2027-03-28T03:00:00+02:00 | 2027-03-28T04:00:00+02:00"})
	void enMarzoUnaHoraFijaQueNoExisteSeEsperaALasTres(String cron, String lastSuccess, String expected) {
		assertThat(next(cron, lastSuccess)).isEqualTo(at(expected));
	}

	@ParameterizedTest
	@CsvSource(delimiter = '|', value = {"*/30 2 * * * | 2027-03-27T02:30:00+01:00 | 2027-03-29T02:00:00+02:00",
			"*/30 2 * * * | 2027-03-28T01:59:59+01:00 | 2027-03-29T02:00:00+02:00",
			"0 * * * *    | 2027-03-28T01:00:00+01:00 | 2027-03-28T03:00:00+02:00",
			"0 * * * *    | 2027-03-28T03:00:00+02:00 | 2027-03-28T04:00:00+02:00"})
	void enMarzoConAsteriscoLaHoraQueNoExisteNoSeEspera(String cron, String lastSuccess, String expected) {
		assertThat(next(cron, lastSuccess)).isEqualTo(at(expected));
	}

	@ParameterizedTest
	@ValueSource(strings = {"UTC", "America/New_York", "Pacific/Kiritimati", "Asia/Kolkata"})
	void elPlazoNoDependeDeLaZonaDeLaJvm(String zone) {
		TimeZone previous = TimeZone.getDefault();
		try {
			TimeZone.setDefault(TimeZone.getTimeZone(zone));

			assertThat(JobSchedule.parse("0 2 * * *", DOS_HORAS).deadlineAfter(at("2027-06-10T02:20:00+02:00")))
					.isEqualTo(at("2027-06-11T04:00:00+02:00"));
			assertThat(next("30 2 * * *", "2027-10-31T02:10:00+01:00")).isEqualTo(at("2027-11-01T02:30:00+01:00"));
			assertThat(next("0 2 * * *", "2027-03-27T02:10:00+01:00")).isEqualTo(at("2027-03-28T03:00:00+02:00"));
		} finally {
			TimeZone.setDefault(previous);
		}
	}

	@ParameterizedTest
	@NullAndEmptySource
	@ValueSource(strings = {
			// otro número de campos o basura
			"   ", "0", "0 2 * *", "0 0 2 * * *", "0 0 2 * * * 2027", "a b c d e", "0 2 * * *; rm -rf /",
			// fuera de rango o mal formado
			"60 * * * *", "-1 * * * *", "0 24 * * *", "0 2 0 * *", "0 2 32 * *", "0 2 * 0 *", "0 2 * 13 *", "0 2 * * 8",
			"*/0 * * * *", "0 5-1 * * *", "99999999999999999999 * * * *",
			// sintaxis propia de Spring
			"0 2 L * *", "0 2 15W * *", "0 2 * * 5L", "0 2 * * 1#2", "0 2 ? * *", "0 2 * * ?", "5/15 * * * *",
			"@yearly", "@annually", "@monthly", "@weekly", "@daily", "@midnight", "@hourly", "@reboot",
			// día del mes y de la semana a la vez
			"0 2 1 * 1", "0 2 1-7 * 0",
			// fechas que no existen
			"0 2 30 2 *", "0 2 31 4 *"})
	void unCronQueNoValeSeRechaza(String cron) {
		assertThatThrownBy(() -> JobSchedule.parse(cron, DOS_HORAS)).isInstanceOf(IllegalArgumentException.class)
				.hasMessageMatching("(?s).*\\S.*");
	}

	@Test
	void unCronEnormeSeRechaza() {
		String cron = "1,".repeat(500_000) + "x * * * *";

		assertThatThrownBy(() -> JobSchedule.parse(cron, DOS_HORAS)).isInstanceOf(IllegalArgumentException.class);
	}

	@ParameterizedTest
	@ValueSource(strings = {"PT-0.000000001S", "PT-2H"})
	void unaToleranciaNegativaSeRechaza(String grace) {
		assertThatThrownBy(() -> JobSchedule.parse("0 2 * * *", Duration.parse(grace)))
				.isInstanceOf(IllegalArgumentException.class).hasMessageMatching("(?s).*\\S.*");
	}

	@Test
	void unaToleranciaNulaSeRechaza() {
		assertThatThrownBy(() -> JobSchedule.parse("0 2 * * *", null)).isInstanceOf(IllegalArgumentException.class)
				.hasMessageMatching("(?s).*\\S.*");
	}

	@Test
	void unaToleranciaCeroVale() {
		assertThat(next("0 2 * * *", "2027-06-10T02:20:00+02:00")).isEqualTo(at("2027-06-11T02:00:00+02:00"));
	}
}
