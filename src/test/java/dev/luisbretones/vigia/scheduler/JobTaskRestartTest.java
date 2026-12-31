package dev.luisbretones.vigia.scheduler;

import java.util.List;

import org.junit.jupiter.api.Test;

import dev.luisbretones.vigia.job.JobDefinition;
import dev.luisbretones.vigia.persistence.JdbcStateStore;
import dev.luisbretones.vigia.state.SavedState;
import dev.luisbretones.vigia.state.ServiceStatus;

import static org.assertj.core.api.Assertions.assertThat;

/** Cada arranque() es un proceso nuevo que solo comparte la base. */
class JobTaskRestartTest extends JobTaskFixture {

	@Test
	void reiniciarEstandoCaidoNoRepiteYElExitoPosteriorRecupera() {
		JobTask task = arranque();
		task.run();
		pasadaEn(task, "2027-06-10T04:00:00+02:00");

		pasadaEn(arranque(), "2027-06-10T05:00:00+02:00");
		successAt("2027-06-10T06:00:00+02:00");
		pasadaEn(arranque(), "2027-06-10T06:00:00+02:00");
		arranque().run();

		assertThat(notifier.attempts).containsExactly(caida("10/06/2027 04:00"), recuperado("11/06/2027 04:00"));
	}

	@Test
	void unPlazoVencidoConVigiaParadoDaUnaSolaAlertaAlVolver() {
		arranque().run();

		pasadaEn(arranque(), "2027-06-13T12:00:00+02:00");
		arranque().run();

		assertThat(notifier.attempts).containsExactly(caida("10/06/2027 04:00"));
	}

	@Test
	void unaAlertaRechazadaSeEnviaEnLaPasadaSiguiente() {
		JobTask task = arranque();
		task.run();
		notifier.failing = true;
		pasadaEn(task, "2027-06-10T04:00:00+02:00");
		assertThat(row()).isEqualTo(down(caida("10/06/2027 04:00"), null));

		notifier.failing = false;
		task.run();
		task.run();

		assertThat(notifier.delivered).containsExactly(caida("10/06/2027 04:00"));
		assertThat(row()).isEqualTo(down(null, null));
	}

	@Test
	void unaAlertaRechazadaSeEnviaTambienTrasReiniciar() {
		JobTask task = arranque();
		task.run();
		notifier.failing = true;
		pasadaEn(task, "2027-06-10T04:00:00+02:00");

		notifier.failing = false;
		arranque().run();
		arranque().run();

		assertThat(notifier.delivered).containsExactly(caida("10/06/2027 04:00"));
		assertThat(row()).isEqualTo(down(null, null));
	}

	@Test
	void dosTrabajosYUnCheckConElMismoNombreNoSeMezclan() {
		JobDefinition otro = job("rsync", "0 2 * * *", 2);
		JdbcStateStore checks = new JdbcStateStore(database.app());
		checks.save(ID, new SavedState(ServiceStatus.UP, null));
		JobTask dump = arranque();
		JobTask rsync = arranque(otro);
		dump.run();
		rsync.run();
		successAt("rsync", "2027-06-10T02:20:00+02:00");
		pasadaEn(dump, "2027-06-10T04:00:00+02:00");
		rsync.run();

		checks.resetMissing(List.of());

		assertThat(notifier.attempts).containsExactly(caida("10/06/2027 04:00"));
		assertThat(row()).isEqualTo(down(null, null));
		assertThat(row("rsync") == null || row("rsync").status() == ServiceStatus.UP).isTrue();
		assertThat(database.row(ID)).isEqualTo(new SavedState(ServiceStatus.UP, null));
	}

	@Test
	void retiradoEstandoCaidoYDeclaradoOtraVezEmpiezaLimpioYVuelveAAvisar() {
		JobTask task = arranque();
		task.run();
		notifier.failing = true;
		pasadaEn(task, "2027-06-10T04:00:00+02:00");
		notifier.failing = false;
		notifier.attempts.clear();

		watchStore().retireMissing(List.of());
		task = arranque();
		pasadaEn(task, "2027-06-20T00:20:00+02:00");
		assertThat(notifier.attempts).isEmpty();
		pasadaEn(task, "2027-06-20T04:00:00+02:00");

		assertThat(notifier.delivered).containsExactly(caida("20/06/2027 04:00"));
		assertThat(row()).isEqualTo(down(null, null));
	}
}
