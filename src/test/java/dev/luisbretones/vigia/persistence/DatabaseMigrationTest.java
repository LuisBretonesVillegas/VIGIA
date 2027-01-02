package dev.luisbretones.vigia.persistence;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.jdbc.core.JdbcTemplate;

import dev.luisbretones.vigia.state.SavedState;
import dev.luisbretones.vigia.state.ServiceStatus;
import dev.luisbretones.vigia.support.TestPostgres;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

@ExtendWith(OutputCaptureExtension.class)
class DatabaseMigrationTest {

	private static final String SECRET = "clave-secreta-de-migracion";
	private static final String FALLO = "No se pudo migrar: ";

	private record Result(int code, String out, String err) {
	}

	private static Result migrar(Map<String, String> environment) {
		ByteArrayOutputStream out = new ByteArrayOutputStream();
		ByteArrayOutputStream err = new ByteArrayOutputStream();
		int code = DatabaseMigration.run(environment, new PrintStream(out, true, StandardCharsets.UTF_8),
				new PrintStream(err, true, StandardCharsets.UTF_8));
		return new Result(code, out.toString(StandardCharsets.UTF_8), err.toString(StandardCharsets.UTF_8));
	}

	private static Map<String, String> entorno(String url) {
		Map<String, String> environment = new HashMap<>(TestPostgres.environment(url));
		environment.put("VIGIA_DB_MIGRATION_PASSWORD", SECRET);
		return environment;
	}

	private static String urlSinServidor() {
		try (ServerSocket socket = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
			return "jdbc:postgresql://127.0.0.1:" + socket.getLocalPort() + "/vigia?sslmode=disable";
		} catch (IOException e) {
			throw new UncheckedIOException(e);
		}
	}

	private static void esUnFalloSinSecretos(Result result, String url) {
		assertThat(result.code()).isEqualTo(1);
		assertThat(result.out()).isEmpty();
		assertThat(result.err().lines()).singleElement().asString().startsWith(FALLO);
		assertThat(result.err()).doesNotContain(SECRET, url, "jdbc:");
	}

	@Test
	void unaBaseVaciaSeMigraYLasTablasSonDeVigiaOwner() {
		TestPostgres database = TestPostgres.emptyDatabase();

		Result result = migrar(entorno(database.url()));

		assertThat(result.code()).isZero();
		assertThat(result.out().lines()).containsExactly("Base migrada: 11 migraciones aplicadas");
		assertThat(result.err()).isEmpty();
		assertThat(new JdbcTemplate(database.owner())
				.queryForList("SELECT DISTINCT tableowner FROM pg_tables WHERE schemaname = 'public'", String.class))
				.containsExactly(TestPostgres.OWNER);
		assertThat(database.hasTable("job_watch")).isTrue();
	}

	@Test
	void sinUsuarioDeMigracionSeUsaVigiaOwner() {
		TestPostgres database = TestPostgres.emptyDatabase();
		Map<String, String> environment = entorno(database.url());
		environment.remove("VIGIA_DB_MIGRATION_USER");

		assertThat(migrar(environment).code()).isZero();

		assertThat(new JdbcTemplate(database.owner())
				.queryForObject("SELECT tableowner FROM pg_tables WHERE tablename = 'check_state'", String.class))
				.isEqualTo(TestPostgres.OWNER);
	}

	@Test
	void laSegundaVezNoAplicaNadaYConservaLosDatos() {
		TestPostgres database = TestPostgres.emptyDatabase();
		migrar(entorno(database.url()));
		new JdbcTemplate(database.app()).update("INSERT INTO check_state (check_name, status, pending_alert,"
				+ " updated_at) VALUES ('web', 'DOWN', 'aviso', now())");

		Result result = migrar(entorno(database.url()));

		assertThat(result.code()).isZero();
		assertThat(result.out().lines()).containsExactly("Base migrada: 0 migraciones aplicadas");
		assertThat(database.row("web")).isEqualTo(new SavedState(ServiceStatus.DOWN, "aviso"));
	}

	@Test
	void unaBaseQueNoRespondeFallaConElSqlStateYSinElMensajeOriginal(CapturedOutput output) {
		String url = urlSinServidor();

		Result result = migrar(entorno(url));

		esUnFalloSinSecretos(result, url);
		assertThat(result.err().strip()).matches(FALLO + "\\w+ \\(SQLState \\w{5}\\)");
		assertThat(output.getAll()).doesNotContain(SECRET);
	}

	/** Tarda unos 10 s reales: es el límite de producción. */
	@Test
	void unaBaseQueAceptaYNoContestaNoLaDejaEsperandoSinFin() throws IOException {
		try (ServerSocket hung = new ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))) {
			String url = "jdbc:postgresql://127.0.0.1:" + hung.getLocalPort() + "/vigia?sslmode=disable";

			Result result = assertTimeoutPreemptively(Duration.ofSeconds(25), () -> migrar(entorno(url)));

			esUnFalloSinSecretos(result, url);
		}
	}

	@Test
	void sinPermisosSuficientesFalla() {
		TestPostgres database = TestPostgres.emptyDatabase();
		Map<String, String> environment = entorno(database.url());
		environment.put("VIGIA_DB_MIGRATION_USER", TestPostgres.APP);

		Result result = migrar(environment);

		esUnFalloSinSecretos(result, database.url());
		assertThat(result.err()).contains("SQLState 42501");
		assertThat(database.hasTable("check_state")).isFalse();
	}

	@Test
	void unHistorialConOtroChecksumFalla() {
		TestPostgres database = TestPostgres.migratedDatabase();
		new JdbcTemplate(database.owner())
				.update("UPDATE flyway_schema_history SET checksum = checksum + 1 WHERE version = '1'");

		Result result = migrar(entorno(database.url()));

		esUnFalloSinSecretos(result, database.url());
		assertThat(result.err()).contains("Exception").doesNotContainIgnoringCase("mismatch");
	}

	@ParameterizedTest
	@NullSource
	@ValueSource(strings = {"", "   ", "\t\n"})
	void sinClaveDeMigracionFallaYNombraLaVariable(String password) {
		TestPostgres database = TestPostgres.emptyDatabase();
		Map<String, String> environment = entorno(database.url());
		if (password == null) {
			environment.remove("VIGIA_DB_MIGRATION_PASSWORD");
		} else {
			environment.put("VIGIA_DB_MIGRATION_PASSWORD", password);
		}

		Result result = migrar(environment);

		esUnFalloSinSecretos(result, database.url());
		assertThat(result.err()).contains("VIGIA_DB_MIGRATION_PASSWORD");
		assertThat(database.hasTable("flyway_schema_history")).isFalse();
	}

	@ParameterizedTest
	@ValueSource(strings = {"jdbc:postgresql://vigia_owner:%s@127.0.0.1:%d/vigia",
			"jdbc:postgresql://%s@127.0.0.1:%d/vigia", "postgresql://vigia_owner:%s@127.0.0.1:%d/vigia"})
	void unaUrlConCredencialesSeRechazaSinCopiarla(String pattern, CapturedOutput output) {
		TestPostgres database = TestPostgres.emptyDatabase();
		String url = pattern.formatted(SECRET, database.port());

		Result result = migrar(entorno(url));

		esUnFalloSinSecretos(result, url);
		assertThat(result.err()).containsIgnoringCase("variable").doesNotContain("@127.0.0.1");
		assertThat(output.getAll()).doesNotContain(SECRET);
	}

	static Stream<String> urlsQueNoValen() {
		return Stream.of("", "   ", SECRET, "http://127.0.0.1/" + SECRET, "jdbc:mysql://127.0.0.1/" + SECRET,
				"jdbc:postgresql://127.0.0.1:" + SECRET + "/vigia", urlSinServidor() + "&password=" + SECRET,
				urlSinServidor() + "&x=" + "a".repeat(100_000));
	}

	@ParameterizedTest
	@MethodSource("urlsQueNoValen")
	void unaUrlQueNoValeFallaSinEscribirElSecretoNiLaUrl(String url, CapturedOutput output) {
		Result result = migrar(entorno(url));

		assertThat(result.code()).isEqualTo(1);
		assertThat(result.out()).isEmpty();
		assertThat(result.err().lines()).singleElement().asString().startsWith(FALLO).hasSizeLessThan(300);
		assertThat(result.err()).doesNotContain(SECRET, "jdbc:");
		assertThat(output.getAll()).doesNotContain(SECRET);
	}

	@Test
	void conLaClaveEnLaUrlYLaBaseEnMarchaTampocoSale(CapturedOutput output) {
		TestPostgres database = TestPostgres.emptyDatabase();
		String url = database.url() + "&password=" + SECRET;

		Result result = migrar(entorno(url));

		assertThat(result.out() + result.err() + output.getAll()).doesNotContain(SECRET);
		assertThat(result.out() + result.err()).doesNotContain(url, "jdbc:");
	}
}
