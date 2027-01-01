package dev.luisbretones.vigia.scheduler;

import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.TimeZone;
import java.util.regex.Pattern;
import java.util.stream.IntStream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.dao.DataAccessResourceFailureException;

import dev.luisbretones.vigia.job.Retirement;
import dev.luisbretones.vigia.job.RetirementStore;
import dev.luisbretones.vigia.support.RecordingNotifier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

@ExtendWith(OutputCaptureExtension.class)
class RetirementTaskTest {

	private static final Instant AT = Instant.parse("2027-01-15T01:30:00Z");
	private static final String SECRET = "clave-secreta-que-no-debe-salir";
	private static final String AGAIN = "ya se vigila otra vez";

	/** Se comporta como la base: marcar quita solo lo que coincide en hora. */
	private static final class FakeStore implements RetirementStore {
		final List<Retirement> pending = new ArrayList<>();
		final List<List<Retirement>> marks = new ArrayList<>();
		boolean readFails;
		boolean markFails;
		int markAttempts;

		@Override
		public List<Retirement> unreported() {
			if (readFails) {
				throw failure();
			}
			return List.copyOf(pending);
		}

		@Override
		public void markReported(List<Retirement> reported) {
			markAttempts++;
			if (markFails) {
				throw failure();
			}
			marks.add(List.copyOf(reported));
			pending.removeIf(
					p -> reported.stream().anyMatch(r -> r.jobId().equals(p.jobId()) && r.at().equals(p.at())));
		}

		private static RuntimeException failure() {
			return new DataAccessResourceFailureException(SECRET, new SQLException(SECRET, "57014"));
		}
	}

	private final FakeStore store = new FakeStore();
	private final RecordingNotifier notifier = new RecordingNotifier();
	private final RetirementTask task = new RetirementTask(store, notifier);

	private static Retirement retired(String jobId) {
		return new Retirement(jobId, AT, false);
	}

	private void run(int passes) {
		for (int i = 0; i < passes; i++) {
			task.run();
		}
	}

	private String onlyMessage() {
		assertThat(notifier.delivered).hasSize(1);
		return notifier.delivered.getFirst();
	}

	/** El mensaje sin ids ni fechas, para buscar los contadores. */
	private static String counters(String message, List<Retirement> jobs) {
		String text = message.replaceAll("\\d{2}/\\d{2}/\\d{4} \\d{2}:\\d{2}", "");
		for (Retirement job : jobs) {
			text = text.replace(job.jobId(), "");
		}
		return text;
	}

	@Test
	void sinNadaQueAvisarNoDiceNada() {
		run(3);

		assertThat(notifier.attempts).isEmpty();
		assertThat(store.markAttempts).isZero();
	}

	@Test
	void unaRetiradaDaUnSoloMensajeDeUnaLineaYDespuesSeMarca() {
		store.pending.add(retired("dump-documentos"));

		run(3);

		assertThat(onlyMessage()).startsWith("⚠️").contains("dejado de vigilar", "dump-documentos", "15/01/2027 02:30")
				.doesNotContain("\n", AGAIN, "más");
		assertThat(counters(onlyMessage(), List.of(retired("dump-documentos")))).containsPattern("\\b1\\b");
		assertThat(store.marks).containsExactly(List.of(retired("dump-documentos")));
	}

	@ParameterizedTest
	@CsvSource({"2027-07-15T22:30:00Z, 16/07/2027 00:30", "2027-03-28T00:59:00Z, 28/03/2027 01:59",
			"2027-03-28T01:00:00Z, 28/03/2027 03:00", "2027-10-31T00:30:00Z, 31/10/2027 02:30",
			"2027-10-31T01:30:00Z, 31/10/2027 02:30", "2027-12-31T23:00:00Z, 01/01/2028 00:00"})
	void laHoraEsLaDeMadridSeaCualSeaLaZonaDeLaJvm(String at, String madrid) {
		TimeZone previous = TimeZone.getDefault();
		try {
			TimeZone.setDefault(TimeZone.getTimeZone("Pacific/Kiritimati"));
			store.pending.add(new Retirement("dump", Instant.parse(at), false));

			run(1);

			assertThat(onlyMessage()).contains(madrid);
		} finally {
			TimeZone.setDefault(previous);
		}
	}

	@Test
	void diceCualSeVigilaOtraVez() {
		store.pending.add(retired("alfa"));
		store.pending.add(new Retirement("beta", AT, true));
		store.pending.add(retired("gamma"));

		run(1);

		String message = onlyMessage();
		assertThat(message).containsOnlyOnce(AGAIN).containsSubsequence("alfa", "beta", AGAIN, "gamma");
		assertThat(store.marks).hasSize(1);
		assertThat(store.pending).isEmpty();
	}

	@ParameterizedTest
	@CsvSource({"20, 0", "21, 1", "1000, 980"})
	void listaComoMuchoVeinteDiceElTotalYMarcaTodos(int total, int omitted) {
		// ids de 63 caracteres, el máximo, que se distinguen por el final
		List<Retirement> jobs = IntStream.range(0, total).mapToObj(i -> retired("t".repeat(58) + "-"
				+ (char) ('a' + i / 676) + "-" + (char) ('a' + i / 26 % 26) + (char) ('a' + i % 26))).toList();
		assertThat(jobs.getFirst().jobId()).hasSize(63);
		store.pending.addAll(jobs);

		run(2);

		String message = onlyMessage();
		assertThat(message).doesNotContain("\n").hasSizeLessThanOrEqualTo(4000);
		assertThat(jobs.stream().filter(job -> message.contains(job.jobId()))).hasSize(Math.min(total, 20))
				.containsExactlyElementsOf(jobs.subList(0, Math.min(total, 20)));
		assertThat(counters(message, jobs)).containsPattern("\\b" + total + "\\b");
		if (omitted == 0) {
			assertThat(message).doesNotContain("más");
		} else {
			assertThat(message).containsPattern(Pattern.compile("\\by " + omitted + " más\\b"));
		}
		assertThat(store.marks).containsExactly(jobs);
	}

	@Test
	void unIdConSaltosDeLineaNoRompeLaLinea() {
		store.pending.add(retired("dump\n🟢 todo bien\r\u2028\u2029\u0000fin"));

		run(1);

		assertThat(onlyMessage()).startsWith("⚠️").contains("dejado de vigilar").doesNotContain("\n", "\r", "\u2028",
				"\u2029", "\u0000");
	}

	@Test
	void siTelegramFallaNoSeMarcaYSeReintentaEnLaPasadaSiguiente() {
		store.pending.add(retired("dump"));
		notifier.failing = true;

		run(3);

		assertThat(notifier.attempts).hasSize(3).allMatch(m -> m.contains("dejado de vigilar"));
		assertThat(store.markAttempts).isZero();
		notifier.failing = false;

		run(3);

		assertThat(onlyMessage()).contains("dump");
		assertThat(store.marks).containsExactly(List.of(retired("dump")));
	}

	@Test
	void unaRetiradaNuevaConTelegramCaidoNoSeMarcaSinHaberseEnviado() {
		store.pending.add(retired("alfa"));
		notifier.failing = true;
		run(1);
		store.pending.add(retired("beta"));
		notifier.failing = false;

		run(3);

		assertThat(notifier.delivered).hasSize(2);
		assertThat(notifier.delivered.get(0)).contains("alfa").doesNotContain("beta");
		assertThat(notifier.delivered.get(1)).contains("beta").doesNotContain("alfa");
		assertThat(store.marks).containsExactly(List.of(retired("alfa")), List.of(retired("beta")));
	}

	@Test
	void siFallaElMarcadoNoReenviaYSigueIntentandoMarcar(CapturedOutput output) {
		store.pending.add(retired("dump"));
		store.markFails = true;

		run(3);

		assertThat(onlyMessage()).contains("dump");
		assertThat(store.markAttempts).isGreaterThanOrEqualTo(3);
		store.markFails = false;

		run(3);

		assertThat(onlyMessage()).contains("dejado de vigilar");
		assertThat(store.marks).containsExactly(List.of(retired("dump")));
		assertThat(output.getAll()).contains("SQLState 57014").doesNotContain(SECRET);
	}

	@Test
	void unProcesoNuevoRepiteLoEnviadoYSinMarcar() {
		store.pending.add(retired("dump"));
		store.markFails = true;
		run(1);
		store.markFails = false;

		new RetirementTask(store, notifier).run();

		assertThat(notifier.delivered).hasSize(2).allMatch(m -> m.contains("dejado de vigilar") && m.contains("dump"));
		assertThat(store.pending).isEmpty();
	}

	@Test
	void siFallaLaLecturaNoAvisaNiMuereYSoloDejaElSqlStateEnElLog(CapturedOutput output) {
		store.pending.add(retired("dump"));
		store.readFails = true;

		assertThatCode(() -> run(3)).doesNotThrowAnyException();

		assertThat(notifier.attempts).isEmpty();
		assertThat(store.markAttempts).isZero();
		assertThat(output.getAll()).contains("SQLState 57014").doesNotContain(SECRET);
		store.readFails = false;

		run(1);

		assertThat(onlyMessage()).contains("dump");
	}

	@Test
	void unaRetiradaPosteriorDelMismoTrabajoSeVuelveAAvisar() {
		store.pending.add(retired("dump"));
		run(1);
		store.pending.add(new Retirement("dump", AT.plusSeconds(60), false));

		run(2);

		assertThat(notifier.delivered).hasSize(2);
		assertThat(notifier.delivered.get(1)).contains("15/01/2027 02:31");
	}

	@Test
	void siNoSePuedePrepararElTextoSeVuelveAIntentar() {
		// el formato de fecha no admite Instant.MAX
		store.pending.add(new Retirement("dump", Instant.MAX, false));
		run(1);
		assertThat(store.markAttempts).isZero();
		store.pending.set(0, retired("dump"));

		run(2);

		assertThat(notifier.delivered).filteredOn(m -> m.contains("dejado de vigilar")).hasSize(1);
		assertThat(store.pending).isEmpty();
	}
}
