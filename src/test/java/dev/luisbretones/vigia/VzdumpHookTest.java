package dev.luisbretones.vigia;

import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import dev.luisbretones.vigia.api.ApiSettings;
import dev.luisbretones.vigia.api.CheckinReceiver;
import dev.luisbretones.vigia.api.CheckinServer;
import dev.luisbretones.vigia.api.TokenHash;
import dev.luisbretones.vigia.job.RunOutcome;
import dev.luisbretones.vigia.job.SaveResult;
import dev.luisbretones.vigia.support.ApiClient;
import dev.luisbretones.vigia.support.BackupNode;
import dev.luisbretones.vigia.support.BackupNode.Result;
import dev.luisbretones.vigia.support.TestCertificate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * El hook de vzdump: nunca estropea ni alarga la copia, y solo da por buena una
 * completa.
 */
class VzdumpHookTest {

	private static final String ID = "vzdump-noche";
	private static final String TOKEN = "a1".repeat(32);
	private static final int MIN_GUESTS = 2;
	// lo que puede tardar como mucho una fase, con margen para una máquina cargada
	private static final Duration ONE_PHASE = Duration.ofSeconds(10);

	private record Report(UUID runId, String what) {
	}

	@TempDir
	Path tempDir;

	private final List<Report> reports = new CopyOnWriteArrayList<>();
	private volatile boolean databaseDown;
	private int port;
	private CheckinServer server;
	private BackupNode node;

	@BeforeEach
	void instalar() throws IOException {
		TestCertificate certificate = TestCertificate.shared();
		port = ApiClient.freePort();
		Map<String, String> properties = Map.of("vigia.api.address", "127.0.0.1", "vigia.api.port",
				Integer.toString(port), "vigia.api.cert", certificate.writeCert(tempDir).toString(), "vigia.api.key",
				certificate.writeKey(tempDir).toString());
		CheckinReceiver receiver = new CheckinReceiver() {
			@Override
			public SaveResult receive(String jobId, UUID runId, RunOutcome outcome, Instant finishedAt) {
				save(new Report(runId, outcome.name()));
				return SaveResult.NEW;
			}

			@Override
			public void start(String jobId, UUID runId) {
				save(new Report(runId, "START"));
			}
		};
		server = new CheckinServer(ApiSettings.from(properties::get).orElseThrow(),
				Map.of(ID, new TokenHash(ApiClient.sha256(TOKEN))), receiver, Clock.systemUTC());
		server.open();
		node = new BackupNode(tempDir, ID, MIN_GUESTS, port, TOKEN, certificate.certPem());
	}

	@AfterEach
	void cerrar() {
		server.stop();
	}

	private void save(Report report) {
		if (databaseDown) {
			throw new IllegalStateException("base caída");
		}
		reports.add(report);
	}

	// --- las fases, en el orden de PVE::VZDump ---

	private static List<String> good(int vmid) {
		return phases("backup-start", "pre-stop", "pre-restart", "post-restart", "backup-end", "log-end", vmid);
	}

	private static List<String> bad(int vmid) {
		return phases("backup-start", "pre-stop", "backup-abort", "log-end", vmid);
	}

	private static List<String> phases(Object... phasesAndVmid) {
		List<String> steps = new ArrayList<>();
		for (int i = 0; i < phasesAndVmid.length - 1; i++) {
			steps.add(phasesAndVmid[i] + ":" + phasesAndVmid[phasesAndVmid.length - 1]);
		}
		return steps;
	}

	@SafeVarargs
	private static String[] job(String end, List<String>... guests) {
		List<String> steps = new ArrayList<>(List.of("job-init", "job-start"));
		for (List<String> guest : guests) {
			steps.addAll(guest);
		}
		steps.add(end);
		return steps.toArray(String[]::new);
	}

	private List<String> finals() {
		return reports.stream().map(Report::what).filter(what -> !what.equals("START")).toList();
	}

	private void awaitFinals(String... expected) {
		await().atMost(Duration.ofSeconds(20)).until(() -> finals().size() >= expected.length);
		assertThat(finals()).containsExactlyInAnyOrder(expected);
	}

	private static void untouched(Result result) {
		assertThat(result.output()).isEqualTo("COPIA HECHA\n");
		assertThat(result.exit()).isZero();
	}

	// --- qué es una copia buena ---

	@Test
	void unaCopiaCompletaAvisaDelInicioYDelExitoConElMismoRunId() throws IOException {
		untouched(node.backup(job("job-end", good(100), good(101))));

		awaitFinals("SUCCESS");
		await().atMost(Duration.ofSeconds(10)).until(() -> reports.size() == 2);
		assertThat(reports).extracting(Report::what).containsExactlyInAnyOrder("START", "SUCCESS");
		assertThat(reports).extracting(Report::runId).containsOnly(reports.getFirst().runId());
		assertThat(node.notes()).isEmpty();
		assertThat(node.log()).doesNotContain(TOKEN);
	}

	@Test
	void unaSolaMaquinaFallidaEntreBuenasHaceMalaLaCopia() throws IOException {
		untouched(node.backup(job("job-end", good(100), bad(101), good(102))));

		awaitFinals("FAIL");
	}

	@Test
	void sinMaquinasOConMenosDelMinimoEsUnFallo() throws IOException {
		untouched(node.backup(job("job-end")));
		awaitFinals("FAIL");

		untouched(node.backup(job("job-end", good(100))));
		awaitFinals("FAIL", "FAIL");
	}

	@Test
	void unaCopiaInterrumpidaEsUnFalloAunqueTodasLasMaquinasFuesenBien() throws IOException {
		untouched(node.backup(job("job-abort", good(100), good(101))));

		awaitFinals("FAIL");
	}

	// el aviso de la máquina fallida se perdió, pero falta su final
	@Test
	void unaMaquinaSinFinalHaceMalaLaCopia() throws IOException {
		untouched(node.backup(job("job-end", good(100), good(101), List.of("backup-start:102", "log-end:102"))));

		awaitFinals("FAIL");
	}

	// con el nodo ahogado se pueden perder los dos avisos de la que falla
	@Test
	void unaMaquinaQueEmpiezaYDeLaQueNoSeSabeMasHaceMalaLaCopia() throws IOException {
		untouched(node.backup(job("job-end", good(100), good(101), List.of("backup-start:102"))));

		awaitFinals("FAIL");
	}

	@Test
	void sinApuntesDelInicioNoHayExito() throws IOException {
		List<String> steps = new ArrayList<>(good(100));
		steps.addAll(good(101));
		steps.add("job-end");
		untouched(node.backup(steps.toArray(String[]::new)));

		awaitFinals("FAIL");
	}

	@Test
	void unMinimoQueNoValeNuncaDaExito() throws IOException {
		Path hook = tempDir.resolve("hook");
		for (String minimum : List.of("0", "", "dos", "-1")) {
			Files.writeString(hook,
					Files.readString(hook).replaceFirst("(?m)^min_guests=.*$", "min_guests='" + minimum + "'"));
			untouched(node.backup(job("job-end", good(100), good(101))));
		}

		awaitFinals("FAIL", "FAIL", "FAIL", "FAIL");
	}

	// --- dos a la vez ---

	// job-init corre antes del cerrojo de vzdump: el de la que espera llega en
	// mitad de la otra
	@Test
	void laQueEsperaElCerrojoNoTocaLosApuntesDeLaOtra() throws IOException {
		Path waiting = node.signal("esperando");
		Path unlocked = node.signal("cerrojo");
		List<String> first = new ArrayList<>(List.of("job-init", "job-start"));
		first.addAll(good(100));
		first.add("espera=" + waiting);
		first.addAll(good(101));
		first.add("job-end");
		first.add("apunta=" + unlocked);
		List<String> second = new ArrayList<>(
				List.of("job-init", "apunta=" + waiting, "espera=" + unlocked, "job-start"));
		second.addAll(bad(100));
		second.addAll(good(101));
		second.add("job-end");

		Process a = node.start(first.toArray(String[]::new));
		Process b = node.start(second.toArray(String[]::new));
		assertThat(node.finish(a)).isZero();
		assertThat(node.finish(b)).isZero();

		awaitFinals("SUCCESS", "FAIL");
		await().atMost(Duration.ofSeconds(10)).until(() -> reports.size() == 4);
		assertThat(reports.stream().map(Report::runId).distinct()).hasSize(2);
	}

	// aunque Proxmox cambiase el orden del cerrojo, las fases no se mezclarían
	@Test
	void lasFasesDeOtroVzdumpNoCuentanEnEste() throws IOException {
		Path started = node.signal("empezada");
		Path intruded = node.signal("colada");
		List<String> steps = new ArrayList<>(List.of("job-start"));
		steps.addAll(good(100));
		steps.addAll(List.of("apunta=" + started, "espera=" + intruded, "job-end"));
		Process real = node.start(steps.toArray(String[]::new));
		await().atMost(Duration.ofSeconds(20)).until(() -> Files.exists(started));

		untouched(node.backup("backup-start:200", "backup-end:200", "log-end:200"));
		Files.writeString(intruded, "");

		assertThat(node.finish(real)).isZero();
		// con la máquina de la otra llegaría al mínimo
		awaitFinals("FAIL");
	}

	@Test
	void losApuntesDeUnaCortadaNoCuentanEnLaSiguiente() throws IOException {
		List<String> cut = new ArrayList<>(List.of("job-start"));
		cut.addAll(good(100));
		cut.addAll(good(101));
		cut.add("muere");
		assertThat(node.finish(node.start(cut.toArray(String[]::new)))).isNotZero();
		assertThat(node.notes()).hasSize(1);

		untouched(node.backup(job("job-end", good(100))));

		awaitFinals("FAIL");
		assertThat(node.notes()).isEmpty();
	}

	@Test
	void unaMaquinaSinSuFaseFinalNoEsUnExito() throws IOException {
		untouched(node.backup(job("job-end", good(100), phases("backup-start", "backup-end", 101))));

		awaitFinals("FAIL");
	}

	// --- nada estropea ni alarga la copia ---

	@Test
	void conVigiaApagadaLaCopiaNoSeEntera() throws IOException {
		server.stop();

		Result result = node.backup(job("job-end", good(100), good(101)));

		untouched(result);
		assertThat(result.took()).isLessThan(ONE_PHASE);
		await().atMost(Duration.ofSeconds(20)).until(() -> node.log().contains("el aviso no ha llegado"));
	}

	@Test
	void conVigiaMudaLaCopiaNoEspera() throws IOException {
		server.stop();
		try (ServerSocket mute = new ServerSocket(port, 50, InetAddress.getLoopbackAddress())) {
			assertThat(mute.isBound()).isTrue();

			Result result = node.backup(job("job-end", good(100), good(101)));

			untouched(result);
			assertThat(result.took()).as("curl espera 40 segundos, vzdump no").isLessThan(ONE_PHASE);
		}
	}

	@Test
	void siVigiaNoPuedeGuardarElEmisorReintentaFueraDeLaCopia() throws IOException {
		databaseDown = true;
		untouched(node.backup(job("job-end", good(100), good(101))));

		databaseDown = false;

		awaitFinals("SUCCESS");
	}

	@ParameterizedTest
	@ValueSource(strings = {"vigia-vzdump.sh", "vigia-job.sh"})
	void siFaltaUnScriptLaCopiaSigueYNoHayExito(String script) throws IOException {
		Files.delete(node.scripts.resolve(script));

		untouched(node.backup(job("job-end", good(100), good(101))));

		await().during(Duration.ofSeconds(1)).atMost(Duration.ofSeconds(3)).until(() -> finals().isEmpty());
	}

	@Test
	void unScriptRotoNoRompeLaCopia() throws IOException {
		Files.writeString(node.scripts.resolve("vigia-vzdump.sh"), "echo basura; if\n");

		untouched(node.backup(job("job-end", good(100))));
	}

	@Test
	void unScriptColgadoSeCortaEnCadaFase() throws IOException {
		Files.writeString(node.scripts.resolve("vigia-vzdump.sh"), "trap '' TERM\nsleep 60 & wait; sleep 60\n");

		Result result = node.backup("job-start");

		untouched(result);
		assertThat(result.took()).isLessThan(ONE_PHASE);
	}

	// la carpeta de los apuntes no se puede usar: disco lleno o sin permiso
	@Test
	void siNoSePuedeApuntarLaCopiaSigueYAvisaDelFallo() throws IOException {
		Files.writeString(node.run, "no es una carpeta");

		untouched(node.backup(job("job-end", good(100), good(101))));

		awaitFinals("FAIL");
	}

	@Test
	void sinLosArchivosDeVigiaLaCopiaSigue() throws IOException {
		Files.delete(node.home.resolve("url"));
		Files.delete(node.home.resolve(ID + ".header"));

		untouched(node.backup(job("job-end", good(100), good(101))));

		assertThat(finals()).isEmpty();
	}

	@Test
	void otrasFasesNoHacenNada() throws IOException {
		untouched(node.backup("job-init", "fase-nueva", "fase-nueva:100", ""));

		assertThat(node.notes()).isEmpty();
		assertThat(reports).isEmpty();
	}
}
