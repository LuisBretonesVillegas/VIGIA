package dev.luisbretones.vigia.config;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import dev.luisbretones.vigia.api.TokenHash;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

/** El hash del token de cada trabajo. Ningún mensaje lo copia. */
class JobTokensConfigTest {

	private static final String HASH = "9f86d081884c7d659a2feaa0c55ad015a3bf4f1b2b0b822cd15d6c15b0f00a08";
	private static final String OTHER = "60303ae22b998861bce3b28f33eec1be758a213c86c93c076dbe9f558c11c752";
	private static final String CHECKS = """
			checks:
			  - name: web
			    type: http
			    target: https://ejemplo.com
			    interval_seconds: 60
			    failures_before_alert: 3
			""";

	@TempDir
	Path tempDir;

	private VigiaConfig load(String content) throws IOException {
		return ChecksConfigLoader.load(Files.writeString(tempDir.resolve("config.yml"), content));
	}

	private String errorOf(String content) throws IOException {
		Files.writeString(tempDir.resolve("config.yml"), content);
		Throwable error = catchThrowable(() -> ChecksConfigLoader.load(tempDir.resolve("config.yml")));
		assertThat(error).as("error al cargar").isInstanceOf(ConfigException.class).hasNoCause();
		assertThat(error.getMessage()).hasSizeLessThan(600).doesNotContainPattern("\\p{Cc}");
		return error.getMessage();
	}

	private static String job(String id, String token) {
		return "  - id: " + id + "\n    schedule: \"0 2 * * *\"\n    grace: PT2H\n    token_sha256: " + token + "\n";
	}

	private static String jobs(String... jobs) {
		return CHECKS + "jobs:\n" + String.join("", jobs);
	}

	@Test
	void cadaTrabajoLlevaSuHash() throws IOException {
		VigiaConfig config = load(jobs(job("dump-a", HASH), job("dump-b", '"' + OTHER + '"')));

		assertThat(config.tokens()).containsOnlyKeys("dump-a", "dump-b").containsEntry("dump-a", new TokenHash(HASH))
				.containsEntry("dump-b", new TokenHash(OTHER));
	}

	@Test
	void sinTrabajosNoHayHashes() throws IOException {
		assertThat(load(CHECKS).tokens()).isEmpty();
	}

	@Test
	void unTrabajoSinHashNoArrancaYDiceCual() throws IOException {
		String complete = job("dump-b", OTHER);
		String without = complete.substring(0, complete.indexOf("    token_sha256"));

		assertThat(errorOf(jobs(job("dump-a", HASH), without))).contains("trabajo 2", "dump-b", "falta 'token_sha256'");
	}

	// "9f86...": 64 cifras hexadecimales en minúscula y nada más
	@ParameterizedTest
	@ValueSource(strings = {"\"9F86D081884C7D659A2FEAA0C55AD015A3BF4F1B2B0B822CD15D6C15B0F00A08\"",
			"\"9f86d081884c7d659a2feaa0c55ad015a3bf4f1b2b0b822cd15d6c15b0f00a0\"",
			"\"9f86d081884c7d659a2feaa0c55ad015a3bf4f1b2b0b822cd15d6c15b0f00a088\"",
			"\" 9f86d081884c7d659a2feaa0c55ad015a3bf4f1b2b0b822cd15d6c15b0f00a08\"",
			"\"9f86d081884c7d659a2feaa0c55ad015a3bf4f1b2b0b822cd15d6c15b0f00a08\\n\"",
			"\"9f86d081884c7d659a2feaa0c55ad015a3bf4f1b2b0b822cd15d6c15b0f00a0g\"",
			"\"sha256:9f86d081884c7d659a2feaa0c55ad015a3bf4f1b2b0b822cd15d6c15b0f00a08\"",
			"\"9f86d081884c7d659a2feaa0c55ad015a3bf4f1b2b0b822cd15d6c15b0f00a08  -\"",
			"\"٩f86d081884c7d659a2feaa0c55ad015a3bf4f1b2b0b822cd15d6c15b0f00a08\"", "\"\"", "\" \""})
	void unHashMalEscritoEsErrorYNoSeCopia(String value) throws IOException {
		assertThat(errorOf(jobs(job("dump-a", value)))).contains("trabajo 1", "dump-a", "token_sha256", "64")
				.doesNotContainIgnoringCase("9f86").doesNotContain("d081884c");
	}

	// sin comillas, YAML toma estos hashes por números
	@ParameterizedTest
	@ValueSource(strings = {"1234567812345678123456781234567812345678123456781234567812345678",
			"12345678123456781234567812345678123456781234567812345678123456e8"})
	void unHashQueYamlTomaPorNumeroPideComillasYNoSeCopia(String digits) throws IOException {
		assertThat(errorOf(jobs(job("dump-a", digits)))).contains("trabajo 1", "token_sha256", "comillas")
				.doesNotContain("12345678");
		assertThat(load(jobs(job("dump-a", '"' + digits + '"'))).tokens()).containsEntry("dump-a",
				new TokenHash(digits));
	}

	@Test
	void unaListaComoHashEsErrorYNoSeCopia() throws IOException {
		assertThat(errorOf(jobs(job("dump-a", "[" + HASH + "]")))).contains("trabajo 1", "token_sha256")
				.doesNotContain("9f86");
	}

	@Test
	void dosTrabajosConElMismoHashEsErrorYNoSeCopia() throws IOException {
		assertThat(errorOf(jobs(job("dump-a", HASH), job("dump-b", HASH))))
				.contains("trabajo 2", "dump-b", "token_sha256").doesNotContain("9f86");
	}

	// un hash fuera de su sitio tampoco se copia
	@ParameterizedTest
	@ValueSource(strings = {"    \"token_sha256 del trabajo de copias " + HASH + "\": 1\n",
			"\"token_sha256 del trabajo de copias " + HASH + "\": 1\n", "    " + HASH + ": 1\n",
			"    \"" + HASH + "\": 1\n    \"" + HASH + "\": 2\n", "    \"token_sha256 " + HASH + "\": 1\n",
			HASH + ": 1\n", "    token_sha256 " + HASH + "\n", "    token_sha256: *" + HASH + "\n",
			"    token_sha256: !" + HASH + " x\n", "    token_sha256: " + HASH + ": x\n"})
	void unHashMalColocadoNoSaleEnElMensaje(String extra) throws IOException {
		assertThat(errorOf(jobs(job("dump-a", '"' + OTHER + '"')) + extra)).doesNotContain("9f86", "60303ae2");
	}

	@Test
	void unHashEnUnCheckNoSaleEnElMensaje() throws IOException {
		for (String field : new String[]{"type", "interval_seconds", "name"}) {
			String broken = CHECKS.replaceAll(field + ": .*", field + ": " + HASH) + "    target: x\n";

			assertThat(errorOf(broken)).as(field).doesNotContain("9f86");
			assertThat(errorOf(CHECKS.replaceAll(field + ": .*", field + ": \"" + HASH + "\\\\e\"")
					.replace("failures_before_alert: 3", "failures_before_alert: 0"))).as(field).doesNotContain("9f86");
		}
	}

	// el equivalente antiguo no lleva hash y ya fallaría solo por eso
	@Test
	void conHashTampocoSeEscondenClavesRepetidasConOmapNiConFusion() throws IOException {
		String omap = "  - !!omap [id: a, schedule: \"0 2 * * *\", token_sha256: \"" + HASH
				+ "\", grace: PT2H, grace: P7D]\n";
		String merge = "  - <<: {token_sha256: \"" + HASH
				+ "\"}\n    id: a\n    schedule: \"0 2 * * *\"\n    grace: PT2H\n";

		assertThat(errorOf(jobs(omap))).contains("trabajo 1: debe ser un mapa").doesNotContain("9f86");
		assertThat(errorOf(jobs(merge))).contains("<<").doesNotContain("9f86");
	}

	@Test
	void niElHashNiLaConfiguracionSeEscribenEnteros() throws IOException {
		assertThat(new TokenHash(HASH).toString()).doesNotContain("9f86");
		assertThat(load(jobs(job("dump-a", HASH))).toString()).contains("dump-a").doesNotContain("9f86");
	}
}
