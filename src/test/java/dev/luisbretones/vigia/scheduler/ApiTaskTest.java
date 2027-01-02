package dev.luisbretones.vigia.scheduler;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

import dev.luisbretones.vigia.api.CheckinReceiver;
import dev.luisbretones.vigia.job.JobDeadlineCheck;
import dev.luisbretones.vigia.job.SaveResult;

import static dev.luisbretones.vigia.job.RunOutcome.FAIL;
import static dev.luisbretones.vigia.job.RunOutcome.SUCCESS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/** La API se abre, se reintenta y guarda en el trabajo que se vigila. */
@ExtendWith(OutputCaptureExtension.class)
class ApiTaskTest extends JobTaskFixture {

	private static final String CERRADA = "🔴 Vigía no puede abrir su API: los trabajos no pueden avisar."
			+ " Sigue reintentando.";
	private static final String ABIERTA = "🟢 Vigía ha abierto su API: los trabajos ya pueden avisar.";

	private final AtomicInteger attempts = new AtomicInteger();
	private volatile boolean busy;

	private void open() {
		attempts.incrementAndGet();
		if (busy) {
			throw new IllegalStateException("10.0.0.1 texto-ajeno");
		}
	}

	@Test
	void siAbreALaPrimeraNoAvisa() {
		ApiTask task = new ApiTask(this::open, notifier);

		task.run();
		task.run();

		assertThat(notifier.attempts).isEmpty();
	}

	@Test
	void avisaUnaVezAlNoPoderAbrirlaYOtraAlAbrirla(CapturedOutput output) {
		ApiTask task = new ApiTask(this::open, notifier);
		busy = true;
		task.run();
		task.run();
		assertThat(notifier.delivered).containsExactly(CERRADA);

		busy = false;
		task.run();
		task.run();

		assertThat(notifier.delivered).containsExactly(CERRADA, ABIERTA);
		assertThat(output.getAll()).contains("IllegalStateException").doesNotContain("texto-ajeno");
	}

	@Test
	void conTelegramCaidoElAvisoSeReintenta() {
		ApiTask task = new ApiTask(this::open, notifier);
		busy = true;
		notifier.failing = true;
		task.run();
		notifier.failing = false;
		task.run();

		assertThat(notifier.delivered).containsExactly(CERRADA);
	}

	@Test
	void seAbreEnElMomentoYSeReintentaSola() {
		AcceleratedExecutor executor = new AcceleratedExecutor();
		try {
			busy = true;
			new JobScheduler(notifier, executor).keepOpen(this::open);
			assertThat(attempts.get()).as("sin esperar al executor").isPositive();

			busy = false;
			await().atMost(Duration.ofSeconds(5)).until(() -> notifier.delivered.contains(ABIERTA));
		} finally {
			executor.shutdownNow();
		}
	}

	/** El aviso contradictorio lo manda el vigilante de ese mismo trabajo. */
	@Test
	void loRecibidoLlegaAlVigilanteDeSuTrabajo() {
		AcceleratedExecutor executor = new AcceleratedExecutor();
		try {
			JobScheduler scheduler = new JobScheduler(notifier, executor);
			scheduler.watch(List.of(DUMP, job("otro", "0 2 * * *", 2)),
					new JobDeadlineCheck(runStore(), watchStore(), clock), stateStore(), Map.of());
			CheckinReceiver receiver = scheduler.receiver(runStore());
			UUID run = new UUID(1, 1);

			assertThat(receiver.receive(ID, run, SUCCESS, clock.instant())).isEqualTo(SaveResult.NEW);
			assertThat(receiver.receive(ID, run, FAIL, clock.instant())).isEqualTo(SaveResult.REPEATED_DIFFERENT);

			await().atMost(Duration.ofSeconds(10)).until(() -> !notifier.delivered.isEmpty());
			assertThat(notifier.delivered).singleElement().asString().startsWith("⚠️ " + ID + ":")
					.contains(run.toString());
		} finally {
			executor.shutdownNow();
		}
	}
}
