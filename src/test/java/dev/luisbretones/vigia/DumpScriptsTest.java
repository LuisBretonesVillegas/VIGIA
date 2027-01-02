package dev.luisbretones.vigia;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.zip.GZIPInputStream;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import dev.luisbretones.vigia.api.ApiSettings;
import dev.luisbretones.vigia.api.CheckinServer;
import dev.luisbretones.vigia.api.TokenHash;
import dev.luisbretones.vigia.job.RunOutcome;
import dev.luisbretones.vigia.job.SaveResult;
import dev.luisbretones.vigia.support.ApiClient;
import dev.luisbretones.vigia.support.DumpHost;
import dev.luisbretones.vigia.support.DumpHost.Result;
import dev.luisbretones.vigia.support.TestCertificate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/** Los volcados de deploy/ contra la API de verdad, con TLS y en loopback. */
class DumpScriptsTest {

	private static final String ID = "dump-documentos";
	private static final String TOKEN = "a1".repeat(32);
	private static final int NOT_REPORTED = 2;
	private static final int USAGE = 64;
	private static final int BUSY = 75;

	private record Report(UUID runId, RunOutcome outcome, Instant finishedAt, List<Path> filesThen) {
	}

	@TempDir
	Path tempDir;

	private final List<Report> reports = new CopyOnWriteArrayList<>();
	// cuántos avisos no se pueden guardar: la API responde 503
	private volatile int unsaved;
	private CheckinServer server;
	private DumpHost host;

	@BeforeEach
	void abrir() throws IOException {
		TestCertificate certificate = TestCertificate.shared();
		int port = ApiClient.freePort();
		Map<String, String> properties = Map.of("vigia.api.address", "127.0.0.1", "vigia.api.port",
				Integer.toString(port), "vigia.api.cert", certificate.writeCert(tempDir).toString(), "vigia.api.key",
				certificate.writeKey(tempDir).toString());
		host = new DumpHost(tempDir, ID, port, TOKEN, certificate.certPem());
		server = new CheckinServer(ApiSettings.from(properties::get).orElseThrow(),
				Map.of(ID, new TokenHash(ApiClient.sha256(TOKEN))), (job, run, outcome, finished) -> {
					reports.add(new Report(run, outcome, finished, host.files()));
					if (reports.size() <= unsaved) {
						throw new IllegalStateException("base caída");
					}
					return SaveResult.NEW;
				}, Clock.systemUTC());
		server.open();
	}

	@AfterEach
	void cerrar() throws IOException {
		host.letItFinish();
		server.stop();
	}

	private List<RunOutcome> outcomes() {
		return reports.stream().map(Report::outcome).toList();
	}

	private Path lastGood() throws IOException {
		return Files.writeString(host.dumps.resolve(ID + "-anterior.dump"), "el último bueno");
	}

	private void onlyTheLastGoodRemains(Path lastGood) throws IOException {
		assertThat(host.files()).containsExactly(lastGood);
		assertThat(lastGood).hasContent("el último bueno");
	}

	private Process startWaiting(String kind) throws IOException {
		Process process = host.mode("espera").startDump(kind, ID);
		await().atMost(Duration.ofSeconds(10)).until(() -> host.waitingDump() != null);
		return process;
	}

	private static void signal(String name, long pid) throws IOException, InterruptedException {
		assertThat(new ProcessBuilder("kill", "-" + name, Long.toString(pid)).start().waitFor()).isZero();
	}

	// --- un volcado bueno ---

	@ParameterizedTest
	@CsvSource({"postgres,.dump", "mariadb,.sql.gz"})
	void unVolcadoBuenoAvisaCuandoYaTieneSuNombreDefinitivo(String kind, String extension) throws IOException {
		Path lastGood = lastGood();
		Instant before = Instant.now().minusSeconds(1);

		Result result = host.dump(kind, ID);

		assertThat(result.exit()).as(result.output()).isZero();
		assertThat(outcomes()).containsExactly(RunOutcome.SUCCESS);
		assertThat(reports.getFirst().finishedAt()).isBetween(before, Instant.now());
		assertThat(host.files()).hasSize(2).contains(lastGood).isEqualTo(reports.getFirst().filesThen());
		Path created = host.files().stream().filter(file -> !file.equals(lastGood)).findFirst().orElseThrow();
		assertThat(created.getFileName().toString()).startsWith(ID + "-").endsWith(extension);
		assertThat(PosixFilePermissions.toString(Files.getPosixFilePermissions(created))).isEqualTo("rw-------");
		assertThat(lastGood).hasContent("el último bueno");
	}

	@Test
	void elVolcadoDeMariadbSePuedeLeerEntero() throws IOException {
		host.dump("mariadb", ID);

		try (GZIPInputStream in = new GZIPInputStream(Files.newInputStream(host.files().getFirst()))) {
			assertThat(new String(in.readAllBytes())).startsWith("CREATE TABLE").contains("-- Dump completed");
		}
	}

	@Test
	void dosVolcadosBuenosSeguidosNoSePisan() throws IOException {
		assertThat(host.dump("postgres", ID).exit()).isZero();
		assertThat(host.dump("postgres", ID).exit()).isZero();

		assertThat(host.files()).hasSize(2);
		assertThat(reports).extracting(Report::runId).doesNotHaveDuplicates();
	}

	// --- uno roto ---

	@ParameterizedTest
	@CsvSource({"postgres,vacio", "postgres,cortado", "postgres,falla", "postgres,lleno", "mariadb,vacio",
			"mariadb,cortado", "mariadb,falla", "mariadb,lleno"})
	void unVolcadoRotoAvisaDelFalloYNoTocaElUltimoBueno(String kind, String mode) throws IOException {
		Path lastGood = lastGood();

		Result result = host.mode(mode).dump(kind, ID);

		assertThat(result.exit()).as(result.output()).isEqualTo(1);
		assertThat(outcomes()).containsExactly(RunOutcome.FAIL);
		onlyTheLastGoodRemains(lastGood);
	}

	@ParameterizedTest
	@ValueSource(strings = {"postgres", "mariadb"})
	void unVolcadoMasPequenoQueElMinimoEsUnFallo(String kind) throws IOException {
		Result result = host
				.finish(host.start(kind, ID, host.dumps.toString(), "1000000", kind.equals("mariadb") ? "tienda" : ""));

		assertThat(result.exit()).isEqualTo(1);
		assertThat(outcomes()).containsExactly(RunOutcome.FAIL);
		assertThat(host.files()).isEmpty();
	}

	@ParameterizedTest
	@CsvSource({"postgres,pg_dump", "postgres,pg_restore", "mariadb,mariadb-dump"})
	void siFaltaUnProgramaAvisaDelFallo(String kind, String tool) throws IOException {
		host.removeTool(tool);

		assertThat(host.dump(kind, ID).exit()).isEqualTo(1);
		assertThat(outcomes()).containsExactly(RunOutcome.FAIL);
		assertThat(host.files()).isEmpty();
	}

	@Test
	void sinPermisoDeEscrituraAvisaDelFallo() throws IOException {
		Path lastGood = lastGood();
		Files.setPosixFilePermissions(host.dumps, PosixFilePermissions.fromString("r-xr-xr-x"));
		try {
			assertThat(host.dump("mariadb", ID).exit()).isEqualTo(1);
		} finally {
			Files.setPosixFilePermissions(host.dumps, PosixFilePermissions.fromString("rwxr-xr-x"));
		}

		assertThat(outcomes()).containsExactly(RunOutcome.FAIL);
		onlyTheLastGoodRemains(lastGood);
	}

	// un disco sin montar: crear la carpeta llenaría el disco del sistema
	@Test
	void siLaCarpetaNoExisteAvisaDelFalloYNoLaCrea() throws IOException {
		Path missing = tempDir.resolve("sin-montar");

		assertThat(host.finish(host.start("postgres", ID, missing.toString(), "10")).exit()).isEqualTo(1);

		assertThat(outcomes()).containsExactly(RunOutcome.FAIL);
		assertThat(missing).doesNotExist();
	}

	@ParameterizedTest
	@CsvSource({"postgres,TERM,143", "mariadb,TERM,143", "postgres,INT,130", "postgres,HUP,129"})
	void unaSenalCortaElVolcadoYAvisaDelFallo(String kind, String signal, int exit)
			throws IOException, InterruptedException {
		Path lastGood = lastGood();
		Process process = startWaiting(kind);
		long dump = host.waitingDump();

		// solo al script: tiene que parar él a sus hijos
		signal(signal, process.pid());
		Result result = host.finish(process);

		assertThat(result.exit()).as(result.output()).isEqualTo(exit);
		assertThat(outcomes()).containsExactly(RunOutcome.FAIL);
		assertThat(ProcessHandle.of(dump).filter(ProcessHandle::isAlive)).isEmpty();
		onlyTheLastGoodRemains(lastGood);
	}

	// --- el aviso ---

	@ParameterizedTest
	@CsvSource({"bueno,SUCCESS,0", "cortado,FAIL,1"})
	void siNoSeGuardaReintentaConElMismoRunIdYLaMismaHora(String mode, RunOutcome outcome, int exit)
			throws IOException {
		unsaved = 2;

		assertThat(host.mode(mode).dump("postgres", ID).exit()).isEqualTo(exit);

		assertThat(outcomes()).containsExactly(outcome, outcome, outcome);
		assertThat(reports).extracting(Report::runId).containsOnly(reports.getFirst().runId());
		assertThat(reports).extracting(Report::finishedAt).containsOnly(reports.getFirst().finishedAt());
	}

	@Test
	void siNuncaSeGuardaSeRindeSinDeclararExitoYConservaElVolcado() throws IOException {
		unsaved = Integer.MAX_VALUE;

		Result result = host.dump("postgres", ID);

		assertThat(result.exit()).isEqualTo(NOT_REPORTED);
		assertThat(outcomes()).containsOnly(RunOutcome.SUCCESS).hasSizeBetween(2, 5);
		assertThat(result.output()).contains("el aviso no ha llegado").doesNotContain("guardado y avisado");
		assertThat(host.files()).hasSize(1);
	}

	@ParameterizedTest
	@CsvSource({"bueno,2", "falla,1"})
	void conLaApiApagadaSaleDistintoDeCero(String mode, int exit) throws IOException {
		server.stop();

		Result result = host.mode(mode).dump("mariadb", ID);

		assertThat(result.exit()).isEqualTo(exit);
		assertThat(result.output()).contains("el aviso no ha llegado");
	}

	@Test
	void conUnTokenQueNoValeNoInsiste() throws IOException {
		Files.writeString(host.home.resolve(ID + ".header"), "Authorization: Bearer " + "b2".repeat(32) + "\n");

		Result result = host.dump("postgres", ID);

		assertThat(result.exit()).isEqualTo(NOT_REPORTED);
		assertThat(result.output()).contains("401");
		assertThat(reports).isEmpty();
		assertThat(host.commandLines().lines().filter(line -> line.startsWith("curl "))).hasSize(1);
	}

	@Test
	void noAvisaAUnServidorConUnCertificadoQueNoConoce() throws IOException {
		Files.writeString(host.home.resolve("api.crt"), TestCertificate.generate("EC").certPem());
		// la configuración de curl del usuario no puede quitar la comprobación
		Files.writeString(host.home.resolve(".curlrc"), "insecure\n");

		assertThat(host.dump("postgres", ID).exit()).isEqualTo(NOT_REPORTED);

		assertThat(reports).isEmpty();
	}

	// sin --capath, curl se fía además de los certificados del sistema
	@Test
	void soloSeFiaDelCertificadoDeVigia() throws IOException {
		host.dump("postgres", ID);

		assertThat(host.commandLines()).contains("--cacert " + host.home.resolve("api.crt"), "--capath /dev/null")
				.doesNotContain("--insecure", " -k ");
	}

	// el éxito ya puede haber llegado: un fallo con el mismo run_id no valdría
	@Test
	void unaSenalMientrasAvisaDelExitoNoLoConvierteEnFallo() throws IOException, InterruptedException {
		unsaved = 1;
		Process process = host.startDump("postgres", ID);
		await().atMost(Duration.ofSeconds(10)).until(() -> reports.size() == 1);

		signal("TERM", process.pid());

		assertThat(host.finish(process).exit()).isZero();
		assertThat(outcomes()).containsExactly(RunOutcome.SUCCESS, RunOutcome.SUCCESS);
		assertThat(host.files()).hasSize(1);
	}

	// --- secretos ---

	@ParameterizedTest
	@CsvSource({"postgres,bueno", "postgres,falla", "mariadb,bueno", "mariadb,falla", "mariadb,opcion",
			"mariadb,sufijo"})
	void niElTokenNiLaClaveSalenEnLosArgumentosNiEnLaSalida(String kind, String mode) throws IOException {
		Result result = host.mode(mode).dump(kind, ID);

		assertThat(host.commandLines()).contains("curl ", "-H @" + host.home.resolve(ID + ".header"));
		assertThat(host.commandLines() + result.output()).doesNotContain(TOKEN, DumpHost.DATABASE_PASSWORD);
	}

	// --- dos a la vez ---

	@Test
	void laSegundaEjecucionSeRetiraYNoEstropeaLaPrimera() throws IOException {
		Process first = startWaiting("postgres");

		Result second = host.dump("postgres", ID);
		assertThat(second.exit()).as(second.output()).isEqualTo(BUSY);
		assertThat(reports).isEmpty();
		assertThat(first.isAlive()).isTrue();

		host.letItFinish();
		assertThat(host.finish(first).exit()).isZero();
		assertThat(outcomes()).containsExactly(RunOutcome.SUCCESS);
		assertThat(host.files()).hasSize(1);
		assertThat(Files.readString(host.files().getFirst())).isEqualTo("PGDMP datos FIN");
	}

	// --- mal llamado ---

	@ParameterizedTest
	@ValueSource(strings = {"", "../otro", "-rf", "Mayusculas", "con espacio", "dos\nlineas"})
	void unIdQueNoValeNoHaceNada(String id) throws IOException {
		Result result = host.finish(host.start("postgres", id, host.dumps.toString(), "10"));

		assertThat(result.exit()).isEqualTo(USAGE);
		assertThat(reports).isEmpty();
		assertThat(host.commandLines()).isEmpty();
		assertThat(host.files()).isEmpty();
	}

	@ParameterizedTest
	@ValueSource(strings = {"", "0", "-1", "10MB", "a[$(touch pwned)]"})
	void unMinimoQueNoValeAvisaDelFallo(String minimum) throws IOException {
		assertThat(host.finish(host.start("postgres", ID, host.dumps.toString(), minimum)).exit()).isEqualTo(1);

		assertThat(outcomes()).containsExactly(RunOutcome.FAIL);
		assertThat(Path.of("pwned")).doesNotExist();
		assertThat(host.files()).isEmpty();
	}

	@ParameterizedTest
	@ValueSource(strings = {"", "--all-databases", "a b"})
	void unaBaseConNombreDeOpcionAvisaDelFalloSinLlamarAMariadb(String database) throws IOException {
		assertThat(host.finish(host.start("mariadb", ID, host.dumps.toString(), "10", database)).exit()).isEqualTo(1);

		assertThat(outcomes()).containsExactly(RunOutcome.FAIL);
		assertThat(host.commandLines()).doesNotContain("mariadb-dump");
	}
}
