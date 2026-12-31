package dev.luisbretones.vigia.scheduler;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/** Un aviso nuevo se añade a los pendientes: ni la caída ni el 🟢 los pisan. */
class JobTaskPendingAppendTest extends JobTaskFixture {

	@Test
	void tresAvisosConTelegramCaidoYDosReiniciosSeEntreganTodosEnOrden() {
		String primera = caida("10/06/2027 04:00");
		String verde = recuperado("11/06/2027 04:00");
		notifier.failing = true;
		arranque().run();
		pasadaEn(arranque(), "2027-06-10T04:00:00+02:00");
		successAt("2027-06-10T05:00:00+02:00");

		// primer reinicio: el 🟢 no pisa la caída pendiente
		pasadaEn(arranque(), "2027-06-10T05:00:00+02:00");
		assertThat(row().pendingAlert()).isEqualTo(primera + "\n" + verde);

		// segundo reinicio: la caída nueva no pisa lo anterior
		pasadaEn(arranque(), "2027-06-11T04:00:00+02:00");
		String todos = primera + "\n" + verde + "\n" + caida("11/06/2027 04:00");
		assertThat(row().pendingAlert()).isEqualTo(todos);
		assertThat(notifier.delivered).isEmpty();

		notifier.failing = false;
		arranque().run();
		arranque().run();

		assertThat(notifier.delivered).containsExactly(todos);
		assertThat(row()).isEqualTo(down(null, "2027-06-10T05:00:00+02:00"));
	}
}
