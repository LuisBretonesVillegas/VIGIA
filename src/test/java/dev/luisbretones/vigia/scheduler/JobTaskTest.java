package dev.luisbretones.vigia.scheduler;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import dev.luisbretones.vigia.job.JobDefinition;
import dev.luisbretones.vigia.job.JobState;
import dev.luisbretones.vigia.state.ServiceStatus;

import static org.assertj.core.api.Assertions.assertThat;

class JobTaskTest extends JobTaskFixture {

	@Test
	void justoAntesDelPlazoNadaYEnElPlazoUnaAlertaConLaHoraDeMadrid() {
		JobTask task = arranque();
		task.run();
		go(PLAZO.minusNanos(1));
		task.run();
		assertThat(notifier.attempts).isEmpty();

		go(PLAZO);
		task.run();

		assertThat(notifier.delivered).containsExactly(caida("10/06/2027 04:00"));
		assertThat(row()).isEqualTo(down(null, null));
	}

	@Test
	void muchasPasadasVencidasDanUnaSolaAlerta() {
		JobTask task = arranque();
		task.run();
		for (String hora : List.of("2027-06-10T04:00:01+02:00", "2027-06-10T05:00:00+02:00",
				"2027-06-11T04:00:00+02:00", "2027-06-20T12:00:00+02:00")) {
			pasadaEn(task, hora);
			task.run();
		}

		assertThat(notifier.attempts).containsExactly(caida("10/06/2027 04:00"));
	}

	@Test
	void unExitoNuevoDaUnaRecuperacionYUnSegundoIncidenteVuelveAAvisar() {
		JobTask task = arranque();
		task.run();
		successAt("2027-06-10T02:20:00+02:00");
		pasadaEn(task, "2027-06-11T04:00:00+02:00");
		assertThat(row()).isEqualTo(down(null, "2027-06-10T02:20:00+02:00"));

		successAt("2027-06-11T05:00:00+02:00");
		pasadaEn(task, "2027-06-11T05:00:00+02:00");
		task.run();
		assertThat(row().status()).isEqualTo(ServiceStatus.UP);
		pasadaEn(task, "2027-06-12T04:00:00+02:00");

		assertThat(notifier.attempts).containsExactly(caida("11/06/2027 04:00"), recuperado("12/06/2027 04:00"),
				caida("12/06/2027 04:00"));
	}

	@Test
	void trasCaerSinNingunExitoElPrimeroRecupera() {
		JobTask task = arranque();
		task.run();
		pasadaEn(task, "2027-06-10T04:00:00+02:00");

		successAt("2027-06-10T05:00:00+02:00");
		pasadaEn(task, "2027-06-10T05:00:00+02:00");

		assertThat(notifier.delivered).containsExactly(caida("10/06/2027 04:00"), recuperado("11/06/2027 04:00"));
	}

	@ParameterizedTest
	@CsvSource({"2027-03-27T02:40:00+01:00, 2027-03-28T05:00:00+02:00, 28/03/2027 05:00",
			"2027-10-30T02:40:00+02:00, 2027-10-31T03:30:00+01:00, 31/10/2027 03:30"})
	void conCambioDeHoraElPlazoYElTextoSonLosDeMadrid(String visto, String plazo, String texto) {
		JobDefinition noche = job("noche", "30 2 * * *", 2);
		JobTask task = arranque(noche);
		pasadaEn(task, visto);
		go(at(plazo).minusNanos(1));
		task.run();
		assertThat(notifier.attempts).isEmpty();

		pasadaEn(task, plazo);

		assertThat(notifier.delivered).containsExactly(caida("noche", texto));
	}

	@Test
	void elEstadoSeGuardaAntesDeEnviar() {
		List<JobState> alEnviar = new ArrayList<>();
		JobTask task = arranque(DUMP, runStore(), stateStore(), message -> alEnviar.add(row()));
		task.run();

		pasadaEn(task, "2027-06-10T04:00:00+02:00");

		assertThat(alEnviar).containsExactly(down(caida("10/06/2027 04:00"), null));
		assertThat(row()).isEqualTo(down(null, null));
	}

	@ParameterizedTest
	@CsvSource({"0 2 * * *, 48", "0 23 * * *, 12"})
	void cambiarElHorarioOAtrasarElRelojNoRecuperaSinExitoNuevo(String cron, int graceHours) {
		JobTask task = arranque();
		task.run();
		successAt("2027-06-10T02:20:00+02:00");
		pasadaEn(task, "2027-06-11T04:00:00+02:00");

		// con el horario nuevo está otra vez en plazo
		pasadaEn(arranque(job(ID, cron, graceHours)), "2027-06-11T05:00:00+02:00");
		// y con el reloj atrasado, también
		pasadaEn(arranque(), "2027-06-10T12:00:00+02:00");

		assertThat(notifier.attempts).containsExactly(caida("11/06/2027 04:00"));
		assertThat(row()).isEqualTo(down(null, "2027-06-10T02:20:00+02:00"));
	}

	@Test
	void unExitoQueYaNoEstaEnPlazoCuandoSeMiraNoRecuperaNiRepiteLaAlerta() {
		JobTask task = arranque();
		task.run();
		pasadaEn(task, "2027-06-10T04:00:00+02:00");

		successAt("2027-06-10T05:00:00+02:00");
		// el plazo siguiente, el 11 a las 04:00, vence sin que Vigía lo mire
		pasadaEn(task, "2027-06-12T05:00:00+02:00");
		task.run();
		assertThat(notifier.attempts).containsExactly(caida("10/06/2027 04:00"));
		assertThat(row().status()).isEqualTo(ServiceStatus.DOWN);

		successAt("2027-06-12T06:00:00+02:00");
		pasadaEn(task, "2027-06-12T06:00:00+02:00");
		assertThat(notifier.delivered).containsExactly(caida("10/06/2027 04:00"), recuperado("13/06/2027 04:00"));
	}

	@Test
	void unExitoConFechaFuturaNoRecuperaNiAlLlegarSuFecha() {
		JobTask task = arranque();
		task.run();
		pasadaEn(task, "2027-06-10T04:00:00+02:00");
		successAt("2027-07-01T02:10:00+02:00");

		pasadaEn(task, "2027-06-10T05:00:00+02:00");
		pasadaEn(task, "2027-07-01T02:10:00+02:00");

		assertThat(notifier.attempts).containsExactly(caida("10/06/2027 04:00"));
		assertThat(row()).isEqualTo(down(null, null));
	}

	@ParameterizedTest
	@ValueSource(booleans = {false, true})
	void siElExitoConocidoAlCaerEraFuturoUnoBuenoPosteriorRecupera(boolean reinicia) {
		JobTask task = arranque();
		task.run();
		successAt("2027-06-10T02:20:00+02:00");
		// el reloj va adelantado: llega un éxito fechado en julio y después vence
		successAt("2027-07-01T02:10:00+02:00");
		pasadaEn(task, "2027-07-01T03:00:00+02:00");
		pasadaEn(task, "2027-07-02T04:00:00+02:00");
		assertThat(row()).isEqualTo(down(null, "2027-07-01T02:10:00+02:00"));

		// se corrige el reloj: el éxito de julio se descarta y el anterior no recupera
		pasadaEn(task, "2027-06-10T12:00:00+02:00");
		assertThat(notifier.attempts).containsExactly(caida("02/07/2027 04:00"));
		if (reinicia) {
			task = arranque();
		}
		successAt("2027-06-10T13:00:00+02:00");
		pasadaEn(task, "2027-06-10T13:00:00+02:00");

		assertThat(notifier.delivered).containsExactly(caida("02/07/2027 04:00"), recuperado("11/06/2027 04:00"));
		assertThat(row().status()).isEqualTo(ServiceStatus.UP);
	}

	@Test
	void siElUnicoExitoConocidoAlCaerEraFuturoUnoBuenoPosteriorRecupera() {
		JobTask task = arranque();
		task.run();
		successAt("2027-07-01T02:10:00+02:00");
		pasadaEn(task, "2027-07-02T04:00:00+02:00");
		pasadaEn(task, "2027-06-10T12:00:00+02:00");

		successAt("2027-06-10T13:00:00+02:00");
		pasadaEn(task, "2027-06-10T13:00:00+02:00");

		assertThat(notifier.delivered).containsExactly(caida("02/07/2027 04:00"), recuperado("11/06/2027 04:00"));
	}
}
