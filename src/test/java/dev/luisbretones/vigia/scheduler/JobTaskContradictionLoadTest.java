package dev.luisbretones.vigia.scheduler;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.IntStream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import dev.luisbretones.vigia.job.RunOutcome;

import static org.assertj.core.api.Assertions.assertThat;

/** Muchas contradicciones: desde varios hilos, seguidas y de golpe. */
class JobTaskContradictionLoadTest extends JobTaskFixture {

	private static String aviso(UUID runId) {
		return "⚠️ " + ID + ": la ejecución " + runId
				+ " ha llegado con dos resultados. Vale el primero: terminó bien. El segundo: falló.";
	}

	private static UUID run(int n) {
		return new UUID(1, n);
	}

	private List<String> lines() {
		return notifier.delivered.stream().flatMap(String::lines).toList();
	}

	private static void report(JobTask task, int n) {
		task.reportContradiction(run(n), RunOutcome.FAIL);
	}

	@Test
	@Timeout(value = 120, unit = TimeUnit.SECONDS)
	void conMuchosHilosInformandoDurantePasadasCadaEjecucionAvisaUnaVez() throws Exception {
		JobTask task = arranque();
		task.run();
		AtomicInteger passes = new AtomicInteger();
		try (ExecutorService threads = Executors.newFixedThreadPool(8)) {
			// 10 ejecuciones nuevas por ronda, para que no se llene un mensaje
			for (int round = 0; round < 8; round++) {
				int first = round * 10;
				int until = passes.get() + 3;
				List<Future<?>> reporters = new ArrayList<>();
				for (int t = 0; t < 8; t++) {
					reporters.add(threads.submit(() -> {
						do {
							for (int n = first; n < first + 10; n++) {
								report(task, n);
							}
							Thread.yield();
						} while (passes.get() < until);
					}));
				}
				while (!reporters.stream().allMatch(Future::isDone)) {
					task.run();
					passes.incrementAndGet();
				}
				for (Future<?> reporter : reporters) {
					reporter.get();
				}
				task.run();
			}
		}

		assertThat(lines())
				.containsExactlyInAnyOrderElementsOf(IntStream.range(0, 80).mapToObj(n -> aviso(run(n))).toList());
	}

	@Test
	void seRecuerdanLasUltimasCienEjecucionesAvisadasYNoMas() {
		JobTask task = arranque();
		for (int n = 1; n <= 100; n++) {
			report(task, n);
			task.run();
		}
		for (int n = 1; n <= 100; n++) {
			report(task, n);
		}
		task.run();
		assertThat(lines()).hasSize(100).doesNotHaveDuplicates();

		report(task, 101);
		task.run();
		// la primera ya se ha olvidado; la tercera todavía no
		report(task, 3);
		report(task, 1);
		task.run();

		assertThat(lines()).hasSize(102).endsWith(aviso(run(101)), aviso(run(1)));
	}

	@Test
	void unaAvalanchaEntreDosPasadasCabeEnUnMensajeYCuentaLosOmitidos() {
		JobTask task = arranque();
		task.run();
		for (int n = 1; n <= 5000; n++) {
			report(task, n);
		}
		assertThat(notifier.attempts).isEmpty();

		task.run();
		task.run();

		assertThat(notifier.delivered).hasSize(1);
		String message = notifier.delivered.getFirst();
		assertThat(message.length()).isLessThanOrEqualTo(4000);
		assertThat(message.lines().findFirst()).contains(aviso(run(1)));
		Matcher omitted = Pattern.compile("(?m)^… avisos omitidos: (\\d+)$").matcher(message);
		assertThat(omitted.find()).isTrue();
		long shown = message.lines().filter(line -> line.startsWith("⚠️ ")).count();
		assertThat(shown + Integer.parseInt(omitted.group(1))).isEqualTo(5000);
	}
}
