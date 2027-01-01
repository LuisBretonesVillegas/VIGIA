package dev.luisbretones.vigia.scheduler;

import java.time.Duration;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import dev.luisbretones.vigia.job.RunOutcome;

import static org.assertj.core.api.Assertions.assertThat;

/** Dos ejecuciones seguidas cuyos avisos llegan cambiados de orden. */
class JobTaskLateReportTest extends JobTaskFixture {

	private final UUID first = new UUID(1, 1);
	private final UUID second = new UUID(1, 2);

	@Test
	void elExitoViejoQueSeReintentaNoTapaElFalloMasNuevo() {
		JobTask task = arranque();
		// la primera pasada guarda el inicio de vigilancia
		task.run();
		RunReceiver receiver = new RunReceiver(DUMP, runStore(), task);
		go(at("2027-06-10T02:05:00+02:00"));
		receiver.receive(second, RunOutcome.FAIL, at("2027-06-10T02:05:00+02:00"));
		go(at("2027-06-10T02:06:00+02:00"));
		receiver.receive(first, RunOutcome.SUCCESS, at("2027-06-10T02:00:00+02:00"));

		task.run();
		pasadaEn(task, "2027-06-10T02:07:00+02:00");

		assertThat(notifier.delivered).containsExactly(fallo("10/06/2027 02:05"));
	}

	@Test
	void elExitoViejoTampocoRecuperaUnTrabajoYaCaido() {
		JobTask task = arranque();
		// la primera pasada guarda el inicio de vigilancia
		task.run();
		RunReceiver receiver = new RunReceiver(DUMP, runStore(), task);
		go(at("2027-06-10T02:05:00+02:00"));
		receiver.receive(second, RunOutcome.FAIL, at("2027-06-10T02:05:00+02:00"));
		task.run();
		go(at("2027-06-10T02:06:00+02:00"));
		receiver.receive(first, RunOutcome.SUCCESS, at("2027-06-10T02:00:00+02:00"));

		task.run();
		arranque().run();

		assertThat(notifier.delivered).containsExactly(fallo("10/06/2027 02:05"));
	}

	@ParameterizedTest
	@ValueSource(longs = {-30, 0, 30})
	void unaCopiaBuenaPosteriorRecuperaAunqueLosRelojesDifieran(long skewSeconds) {
		Duration skew = Duration.ofSeconds(skewSeconds);
		JobTask task = arranque();
		// la primera pasada guarda el inicio de vigilancia
		task.run();
		RunReceiver receiver = new RunReceiver(DUMP, runStore(), task);
		go(at("2027-06-10T02:05:00+02:00"));
		receiver.receive(first, RunOutcome.FAIL, clock.instant().plus(skew));
		task.run();
		go(at("2027-06-10T02:05:10+02:00"));
		receiver.receive(second, RunOutcome.SUCCESS, clock.instant().plus(skew));

		task.run();

		assertThat(notifier.delivered).containsExactly(fallo("10/06/2027 02:05"), recuperado("11/06/2027 04:00"));
	}
}
