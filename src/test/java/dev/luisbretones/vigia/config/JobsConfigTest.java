package dev.luisbretones.vigia.config;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import dev.luisbretones.vigia.job.JobDefinition;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

class JobsConfigTest {

	private static final String CHECKS = """
			checks:
			  - name: web
			    type: http
			    target: https://ejemplo.com
			    interval_seconds: 60
			    failures_before_alert: 3
			""";

	private static final CheckDefinition WEB = new CheckDefinition("web", CheckType.HTTP, "https://ejemplo.com", 60, 3);

	private static final String GOOD_JOB = """
			  - id: dump-documentos
			    schedule: "0 2 * * *"
			    grace: PT2H
			    token_sha256: "%s"
			""".formatted("a".repeat(64));

	@TempDir
	Path tempDir;

	// el nombre no contiene "checks" ni "jobs": la ruta puede salir en el mensaje
	private Path yaml(String content) throws IOException {
		return Files.writeString(tempDir.resolve("config.yml"), content);
	}

	private VigiaConfig load(String content) throws IOException {
		return ChecksConfigLoader.load(yaml(content));
	}

	private String errorOf(String content) throws IOException {
		Path file = yaml(content);
		Throwable error = catchThrowable(() -> ChecksConfigLoader.load(file));
		assertThat(error).as("error al cargar").isInstanceOf(ConfigException.class);
		return error.getMessage();
	}

	private static String job(String id, String schedule, String grace) {
		return "  - id: " + id + "\n    schedule: " + schedule + "\n    grace: " + grace + "\n    token_sha256: \""
				+ hash(id + schedule) + "\"\n";
	}

	/** Uno distinto para cada trabajo del test. */
	private static String hash(String text) {
		try {
			return HexFormat.of()
					.formatHex(MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8)));
		} catch (NoSuchAlgorithmException e) {
			throw new AssertionError(e);
		}
	}

	private static String withJobs(String... jobs) {
		return CHECKS + "jobs:\n" + String.join("", jobs);
	}

	private static void assertShortAndClean(String message) {
		assertThat(message).hasSizeLessThan(600).doesNotContainPattern("\\p{Cc}");
	}

	// --- formato ---

	@Test
	void cargaLosTrabajosEnOrdenConSuHorario() throws IOException {
		VigiaConfig config = load(withJobs(GOOD_JOB, job("dump-fotos", "\"30 3 * * *\"", "PT1H")));

		assertThat(config.checks()).containsExactly(WEB);
		assertThat(config.jobs()).extracting(JobDefinition::id).containsExactly("dump-documentos", "dump-fotos");
		// 01:00 en Madrid: el siguiente es a las 02:00 (01:00Z) más 2 h
		assertThat(config.jobs().getFirst().schedule().deadlineAfter(Instant.parse("2026-01-15T00:00:00Z")))
				.isEqualTo(Instant.parse("2026-01-15T03:00:00Z"));
		assertThat(config.jobs().get(1).schedule().deadlineAfter(Instant.parse("2026-01-15T00:00:00Z")))
				.isEqualTo(Instant.parse("2026-01-15T03:30:00Z"));
	}

	@Test
	void elOrdenDeLasClavesNoImporta() throws IOException {
		VigiaConfig config = load("""
				jobs:
				  - grace: PT2H
				    schedule: "0 2 * * *"
				    id: dump-documentos
				    token_sha256: "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
				""" + CHECKS);

		assertThat(config.checks()).containsExactly(WEB);
		assertThat(config.jobs()).extracting(JobDefinition::id).containsExactly("dump-documentos");
	}

	@ParameterizedTest
	@ValueSource(strings = {"PT0S", "P7D"})
	void admiteLaToleranciaEnSusLimites(String grace) throws IOException {
		assertThat(load(withJobs(job("a", "\"0 2 * * *\"", grace))).jobs()).hasSize(1);
	}

	@Test
	void admiteUnIdDe63Caracteres() throws IOException {
		String id = "a".repeat(63);

		assertThat(load(withJobs(job(id, "\"0 2 * * *\"", "PT2H"))).jobs()).extracting(JobDefinition::id)
				.containsExactly(id);
	}

	// --- sección jobs ---

	@ParameterizedTest
	@ValueSource(strings = {"", "jobs: []\n"})
	void sinSeccionOConListaVaciaNoHayTrabajos(String section) throws IOException {
		VigiaConfig config = load(CHECKS + section);

		assertThat(config.checks()).containsExactly(WEB);
		assertThat(config.jobs()).isEmpty();
	}

	@ParameterizedTest
	@ValueSource(strings = {"jobs:\n", "jobs: ~\n", "jobs: null\n"})
	void jobsSinValorDiceQueSeBorreOSeEscribaLaListaVacia(String section) throws IOException {
		assertThat(errorOf(CHECKS + section)).contains("jobs: []").containsIgnoringCase("borr");
	}

	@ParameterizedTest
	@ValueSource(strings = {"hola", "3", "true", "\"\"", "{}", "{id: a, schedule: \"0 2 * * *\", grace: PT2H}"})
	void jobsQueNoEsListaEsError(String value) throws IOException {
		assertThat(errorOf(CHECKS + "jobs: " + value + "\n")).contains("jobs");
	}

	@ParameterizedTest
	@ValueSource(strings = {"hola", "3", "~", "[a, b]", "[]"})
	void unaEntradaQueNoEsMapaEsError(String entry) throws IOException {
		assertThat(errorOf(withJobs("  - " + entry + "\n"))).contains("trabajo 1");
	}

	@Test
	void unaEntradaEnormeNoSeCopiaAlMensaje() throws IOException {
		assertShortAndClean(errorOf(withJobs("  - " + "x".repeat(50_000) + "\n")));
	}

	// --- claves de la raíz ---

	@ParameterizedTest
	@ValueSource(strings = {"job", "trabajos", "Jobs", "JOBS", "jobs "})
	void unaClaveDesconocidaEnLaRaizEsErrorYDaLasValidas(String key) throws IOException {
		String message = errorOf(CHECKS + "\"" + key + "\":\n" + GOOD_JOB);

		assertThat(message).contains(key, "checks", "jobs");
	}

	@ParameterizedTest
	@ValueSource(strings = {"jobs:\n", "checks: []\njobs:\n"})
	void checksSigueSiendoObligatoria(String start) throws IOException {
		assertThat(errorOf(start + GOOD_JOB)).contains("checks");
	}

	@Test
	void unSegundoDocumentoYamlNoSeIgnora() throws IOException {
		errorOf(CHECKS + "---\njobs:\n" + GOOD_JOB);
	}

	// --- claves de un trabajo y de un check ---

	@ParameterizedTest
	@ValueSource(strings = {"grase", "max_runtime", "min_bytes", "Grace", "name"})
	void unaClaveDesconocidaEnUnTrabajoEsErrorYDiceElTrabajo(String key) throws IOException {
		String message = errorOf(
				withJobs(GOOD_JOB, job("dump-fotos", "\"0 3 * * *\"", "PT1H"), "    " + key + ": PT1H\n"));

		assertThat(message).contains(key, "schedule", "grace", "trabajo 2", "dump-fotos").containsPattern("\\bid\\b");
	}

	@Test
	void unaClaveExtraEnUnCheckSeSigueIgnorando() throws IOException {
		assertThat(load(CHECKS + "    nota: hola\n").checks()).containsExactly(WEB);
	}

	// con la sangría de más, los trabajos se perderían sin decir nada
	@Test
	void jobsDentroDeUnCheckEsError() throws IOException {
		String message = errorOf(
				CHECKS + "    jobs:\n      - id: a\n        schedule: \"0 2 * * *\"\n        grace: PT2H\n");

		assertThat(message).contains("jobs", "web").containsIgnoringCase("sangría");
	}

	static Stream<String> clavesRepetidas() {
		return Stream.of(CHECKS + "jobs:\n" + GOOD_JOB + "jobs: []\n", CHECKS + "jobs: []\njobs:\n" + GOOD_JOB,
				CHECKS + CHECKS, withJobs(GOOD_JOB, "    grace: P7D\n"), withJobs(GOOD_JOB, "    id: otro\n"),
				CHECKS + "    name: otro\n", CHECKS + "    nota: 1\n    nota: 2\n");
	}

	@ParameterizedTest
	@MethodSource("clavesRepetidas")
	void unaClaveRepetidaEnCualquierNivelEsError(String content) throws IOException {
		errorOf(content);
	}

	// --- campos ---

	@ParameterizedTest
	@ValueSource(strings = {"id", "schedule", "grace", "token_sha256"})
	void unCampoQueFaltaOVaVacioEsError(String field) throws IOException {
		List<String> lines = List.of("id: dump-fotos", "schedule: \"0 2 * * *\"", "grace: PT2H",
				"token_sha256: \"" + "b".repeat(64) + "\"");
		for (String replacement : new String[]{null, field + ":", field + ": \"\""}) {
			List<String> broken = lines.stream().map(line -> line.startsWith(field + ":") ? replacement : line)
					.filter(line -> line != null).toList();

			String message = errorOf(withJobs(GOOD_JOB, "  - " + String.join("\n    ", broken) + "\n"));

			assertThat(message).as("con " + replacement).contains("trabajo 2")
					.containsPattern(field.equals("id")
							? "\\bid\\b"
							: field.equals("grace")
									? "grace|PT2H"
									: field.equals("schedule") ? "schedule|cron" : "token_sha256");
		}
	}

	@ParameterizedTest
	@MethodSource("valoresQueNoSonTexto")
	void unNumeroOUnBooleanoPideComillas(String field, String id, String schedule, String grace) throws IOException {
		assertThat(errorOf(withJobs(job(id, schedule, grace)))).contains("trabajo 1", field)
				.containsIgnoringCase("comillas");
	}

	static Stream<Arguments> valoresQueNoSonTexto() {
		String cron = "\"0 2 * * *\"";
		return Stream.of(Arguments.of("id", "010", cron, "PT2H"), Arguments.of("id", "123", cron, "PT2H"),
				Arguments.of("id", "on", cron, "PT2H"), Arguments.of("id", "false", cron, "PT2H"),
				Arguments.of("id", "1.5", cron, "PT2H"), Arguments.of("schedule", "a", "5", "PT2H"),
				Arguments.of("schedule", "a", "true", "PT2H"), Arguments.of("grace", "a", cron, "1:30"),
				Arguments.of("grace", "a", cron, "7200"), Arguments.of("grace", "a", cron, "yes"));
	}

	@ParameterizedTest
	@ValueSource(strings = {"[a]", "{a: b}", "2026-01-01"})
	void unIdDeOtroTipoEsError(String id) throws IOException {
		assertThat(errorOf(withJobs(job(id, "\"0 2 * * *\"", "PT2H")))).contains("trabajo 1", "id");
	}

	@Test
	void unIdRepetidoEsError() throws IOException {
		assertThat(errorOf(withJobs(GOOD_JOB, job("dump-documentos", "\"0 3 * * *\"", "PT1H"))))
				.contains("dump-documentos");
	}

	@ParameterizedTest
	@ValueSource(strings = {"2h", "PT", "dos horas", "02:00", " PT2H"})
	void unaToleranciaMalEscritaPoneUnEjemplo(String grace) throws IOException {
		assertThat(errorOf(withJobs(job("dump-fotos", "\"0 2 * * *\"", "\"" + grace + "\"")))).contains("trabajo 1",
				"dump-fotos", "PT2H");
	}

	@ParameterizedTest
	@ValueSource(strings = {"P8D", "P7DT1S", "-PT1S"})
	void unaToleranciaFueraDeLimitesEsError(String grace) throws IOException {
		assertThat(errorOf(withJobs(job("dump-fotos", "\"0 2 * * *\"", grace)))).contains("trabajo 1", "dump-fotos",
				"La tolerancia");
	}

	@Test
	void elMensajeDiceLaPosicionElIdYElMotivo() throws IOException {
		assertThat(errorOf(withJobs(GOOD_JOB, job("dump-fotos", "\"0 2 * *\"", "PT2H"))))
				.containsPattern("trabajo 2 \\(\\p{Punct}?dump-fotos\\p{Punct}?\\): El cron debe tener 5 campos");
	}

	// --- entradas hostiles ---

	@ParameterizedTest
	@ValueSource(strings = {"Dump-Fotos", "dump fotos", "-dump", "con\\nsalto", "esc\\u001b[31m", "nulo\\0fin"})
	void unIdNoValidoNoSaleEnElMensaje(String escaped) throws IOException {
		String message = errorOf(withJobs(GOOD_JOB, job("\"" + escaped + "\"", "\"0 2 * * *\"", "PT2H")));

		assertThat(message).contains("trabajo 2: ").doesNotContain("Dump-Fotos", "dump fotos", "-dump", "salto", "[31m",
				"nulo");
		assertShortAndClean(message);
	}

	@ParameterizedTest
	@ValueSource(ints = {64, 5000})
	void unIdDemasiadoLargoNoSaleEnElMensaje(int length) throws IOException {
		String message = errorOf(withJobs(GOOD_JOB, job("z".repeat(length), "\"0 2 * * *\"", "PT2H")));

		assertThat(message).contains("trabajo 2: ").doesNotContain("z".repeat(20));
		assertShortAndClean(message);
	}

	@ParameterizedTest
	@ValueSource(strings = {"    grace: nada\n", "    sobra: 1\n", ""})
	void unIdNoValidoNoSaleAunqueFalleOtraCosa(String extra) throws IOException {
		String grace = extra.contains("grace") ? "" : "    grace: PT2H\n";
		String message = errorOf(withJobs("  - id: SECRETO\n    schedule: \"mal\"\n" + grace + extra));

		assertThat(message).contains("trabajo 1: ").doesNotContain("SECRETO");
	}

	@ParameterizedTest
	@ValueSource(strings = {"", "    "})
	void unaClaveDesconocidaHostilSaleSinCaracteresDeControl(String indent) throws IOException {
		String base = indent.isEmpty() ? CHECKS : withJobs(GOOD_JOB);

		String message = errorOf(base + indent + "\"mala\\r\\nERROR falso\\u001b[31m\\0\": 1\n");

		assertThat(message).contains("mala");
		assertShortAndClean(message);
	}

	@ParameterizedTest
	@ValueSource(strings = {"", "    "})
	void unaClaveDesconocidaEnormeSaleRecortada(String indent) throws IOException {
		String base = indent.isEmpty() ? CHECKS : withJobs(GOOD_JOB);
		// con "?" YAML admite claves de más de 1024 caracteres
		String message = errorOf(base + indent + "? " + "k".repeat(5000) + "\n" + indent + ": 1\n");

		assertThat(message).contains("kkkkkkkkkk");
		assertShortAndClean(message);
	}

	@Test
	void unaClaveEnormeRepetidaNoHinchaElMensaje() throws IOException {
		String entry = "? " + "k".repeat(5000) + "\n: 1\n";

		assertThat(errorOf(CHECKS + entry + entry)).hasSizeLessThan(1000);
	}

	@ParameterizedTest
	@ValueSource(strings = {"schedule", "grace"})
	void unValorEnormeNoSeCopiaAlMensaje(String field) throws IOException {
		String huge = "\"" + "9".repeat(50_000) + "\"";
		String message = errorOf(withJobs(
				job("a", field.equals("schedule") ? huge : "\"0 2 * * *\"", field.equals("grace") ? huge : "PT2H")));

		assertThat(message).contains("trabajo 1");
		assertShortAndClean(message);
	}

	// --- checks.example.yml ---

	@Test
	void elEjemploDelRepoNoDeclaraTrabajos() {
		VigiaConfig config = ChecksConfigLoader.load(Path.of("checks.example.yml"));

		assertThat(config.checks()).isNotEmpty();
		assertThat(config.jobs()).isEmpty();
	}

	@Test
	void laPlantillaComentadaDelEjemploEsValida() throws IOException {
		List<String> lines = Files.readAllLines(Path.of("checks.example.yml"));
		assertThat(lines).as("plantilla comentada").anyMatch(line -> line.startsWith("#jobs:"));
		assertThat(lines).filteredOn(line -> line.startsWith("#") && !isTemplate(line))
				.allMatch(line -> line.startsWith("# "));

		VigiaConfig config = load(
				String.join("\n", lines.stream().map(line -> isTemplate(line) ? line.substring(1) : line).toList())
						+ "\n");

		assertThat(config.jobs()).isNotEmpty();
		assertThat(config.checks()).isEqualTo(ChecksConfigLoader.load(Path.of("checks.example.yml")).checks());
	}

	private static boolean isTemplate(String line) {
		return line.startsWith("#jobs:") || line.startsWith("#  - id:") || line.startsWith("#    ");
	}
}
