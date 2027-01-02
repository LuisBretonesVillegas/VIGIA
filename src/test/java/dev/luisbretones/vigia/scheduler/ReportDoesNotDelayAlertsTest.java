package dev.luisbretones.vigia.scheduler;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import dev.luisbretones.vigia.alert.AlertException;
import dev.luisbretones.vigia.alert.AlertNotifier;
import dev.luisbretones.vigia.job.JobDeadlineCheck;
import dev.luisbretones.vigia.persistence.JdbcReportStore;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/** Un informe que se queda colgado al enviarse no frena el 🔴 de un trabajo. */
class ReportDoesNotDelayAlertsTest extends JobTaskFixture {

	@Test
	void conElInformeColgadoElRojoSaleIgualYPararLoCorta() {
		CountDownLatch sending = new CountDownLatch(1);
		CountDownLatch cut = new CountDownLatch(1);
		List<String> delivered = new CopyOnWriteArrayList<>();
		AlertNotifier hanging = message -> {
			if (!message.startsWith("📋")) {
				delivered.add(message);
				return;
			}
			sending.countDown();
			try {
				new CountDownLatch(1).await();
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
				cut.countDown();
				throw new AlertException("interrumpido");
			}
		};
		new JdbcTemplate(database.owner()).update("UPDATE weekly_report SET last_slot = ?::timestamptz",
				Instant.EPOCH.toString());
		JobScheduler scheduler = new JobScheduler(hanging, new AcceleratedExecutor());
		try {
			scheduler.watch(List.of(DUMP), new JobDeadlineCheck(runStore(), watchStore(), clock), stateStore(),
					Map.of());
			scheduler.report(new JdbcReportStore(database.app()), clock, new AcceleratedExecutor());
			await().atMost(Duration.ofSeconds(10)).until(() -> sending.getCount() == 0);

			failAt("2027-06-10T00:25:00+02:00");

			await().atMost(Duration.ofSeconds(10)).until(() -> !delivered.isEmpty());
			assertThat(delivered).singleElement().asString().startsWith("🔴 " + ID);
		} finally {
			scheduler.stop();
		}
		await().atMost(Duration.ofSeconds(5)).until(() -> cut.getCount() == 0);
	}
}
