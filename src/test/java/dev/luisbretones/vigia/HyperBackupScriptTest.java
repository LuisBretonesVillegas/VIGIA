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
import java.util.stream.Stream;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import dev.luisbretones.vigia.api.ApiSettings;
import dev.luisbretones.vigia.api.CheckinServer;
import dev.luisbretones.vigia.api.TokenHash;
import dev.luisbretones.vigia.job.RunOutcome;
import dev.luisbretones.vigia.job.SaveResult;
import dev.luisbretones.vigia.support.ApiClient;
import dev.luisbretones.vigia.support.HyperBackupHost;
import dev.luisbretones.vigia.support.HyperBackupHost.Result;
import dev.luisbretones.vigia.support.TestCertificate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * El lector del registro de Hyper Backup contra la API de verdad. Niveles,
 * tabuladores y textos son los del NAS de Luis (DSM 7.1.1, sonda del
 * 2027-01-02). El usuario, las fechas y los números son inventados, y también
 * las líneas que lo dicen.
 */
class HyperBackupScriptTest {

	private static final String ID = "hyperbackup-nas1";
	private static final String TOKEN = "a1".repeat(32);
	private static final String TASK = "[WebDAV][Hetzner offsite]";
	private static final String OTHER_ID = "hyperbackup-nas2";
	private static final String OTHER_TOKEN = "b2".repeat(32);
	private static final int NOT_REPORTED = 2;
	private static final int USAGE = 64;
	private static final int BUSY = 75;

	private static final String STARTED = info(TASK + " Backup task started.");
	private static final String GOOD = info(
			TASK + " Backup task finished successfully. [1204 files scanned] [1204 files unchanged]");
	private static final String EXCEPTION = err(TASK + " Exception occurred while backing up data. "
			+ "(Failed to resolve the destination address. Please check the DNS setting is correct.)");
	private static final String FAILED = err(TASK + " Failed to run backup task.");

	private record Report(String job, UUID runId, RunOutcome outcome, Instant finishedAt) {
	}

	@TempDir
	Path tempDir;

	private final List<Report> reports = new CopyOnWriteArrayList<>();
	// cuántos avisos no se pueden guardar: la API responde 503
	private volatile int unsaved;
	private CheckinServer server;
	private HyperBackupHost nas;
	private HyperBackupHost otherNas;

	private static String line(String level, String message) {
		return level + "\t2026/12/01 03:38:12\tusuario\t" + message + "\n";
	}

	private static String info(String message) {
		return line("info", message);
	}

	private static String err(String message) {
		return line("err", message);
	}

	@BeforeEach
	void abrir() throws IOException {
		TestCertificate certificate = TestCertificate.shared();
		int port = ApiClient.freePort();
		Map<String, String> properties = Map.of("vigia.api.address", "127.0.0.1", "vigia.api.port",
				Integer.toString(port), "vigia.api.cert", certificate.writeCert(tempDir).toString(), "vigia.api.key",
				certificate.writeKey(tempDir).toString());
		nas = new HyperBackupHost(Files.createDirectory(tempDir.resolve("nas1")), ID, port, TOKEN,
				certificate.certPem());
		otherNas = new HyperBackupHost(Files.createDirectory(tempDir.resolve("nas2")), OTHER_ID, port, OTHER_TOKEN,
				certificate.certPem());
		server = new CheckinServer(ApiSettings.from(properties::get).orElseThrow(), Map.of(ID,
				new TokenHash(ApiClient.sha256(TOKEN)), OTHER_ID, new TokenHash(ApiClient.sha256(OTHER_TOKEN))),
				(job, run, outcome, finished) -> {
					reports.add(new Report(job, run, outcome, finished));
					if (reports.size() <= unsaved) {
						throw new IllegalStateException("base caída");
					}
					return SaveResult.NEW;
				}, Clock.systemUTC());
		server.open();
	}

	@AfterEach
	void cerrar() {
		server.stop();
	}

	private List<RunOutcome> outcomes() {
		return reports.stream().map(Report::outcome).toList();
	}

	private Result pass(int exit) throws IOException, InterruptedException {
		Result result = nas.run(ID, TASK);
		assertThat(result.exit()).as(result.output()).isEqualTo(exit);
		return result;
	}

	/** Cinco minutos después aparecen esas líneas y pasa el script. */
	private Result passWith(String lines, int exit) throws IOException, InterruptedException {
		nas.pass(300);
		nas.append(lines);
		return pass(exit);
	}

	/** El registro ya tenía historia y el script ya lo ha leído una vez. */
	private void alreadyWatching() throws IOException, InterruptedException {
		nas.append(STARTED + FAILED + STARTED + GOOD);
		pass(0);
		assertThat(reports).isEmpty();
	}

	// --- qué cuenta como qué ---

	@ParameterizedTest
	@ValueSource(strings = {"[1204 files scanned] [1204 files unchanged]",
			"[1204 files scanned] [3 new files] [1201 files unchanged]",
			"[1204 files scanned] [3 new files] [1 files modified] [1200 files unchanged]",
			"[1204 files scanned] [1204 new files]"})
	void unaCopiaBuenaAvisaUnaSolaVez(String files) throws Exception {
		alreadyWatching();
		Instant before = Instant.now().minusSeconds(1);

		passWith(STARTED + info(TASK + " Backup task finished successfully. " + files)
				+ info("[Hetzner offsite] Trigger version rotation."), 0);
		passWith("", 0);

		assertThat(outcomes()).containsExactly(RunOutcome.SUCCESS);
		assertThat(reports.getFirst().finishedAt()).isBetween(before, Instant.now());
	}

	@ParameterizedTest
	@ValueSource(strings = {"Failed to run backup task.", "Failed to start backup task.",
			"Exception occurred while backing up data. (Failed to resolve the destination address. "
					+ "Please check the DNS setting is correct.)",
			// inventada: no hay ninguna integridad mala en el registro
			"Backup integrity check is finished. Errors were found."})
	void unErrorDeLaTareaAvisaDelFalloUnaSolaVez(String message) throws Exception {
		alreadyWatching();

		passWith(STARTED + err(TASK + " " + message), 0);
		passWith("", 0);

		assertThat(outcomes()).containsExactly(RunOutcome.FAIL);
	}

	static Stream<String> ignored() {
		String finished = TASK + " Backup task finished successfully.";
		return Stream.of(STARTED, info("[Hetzner offsite] Trigger version rotation."),
				info(TASK + " Backup integrity check has started."),
				info(TASK + " Backup integrity check is finished. No error was found."),
				line("warning",
						" Scheduled backup has been skipped because it collides an undergoing backup task. "
								+ "please re-arrange the backup schedule to avoid collisions."),
				// desde aquí, inventadas: otra tarea, textos desconocidos y otro formato
				info("[WebDAV][Otra] Backup task finished successfully. [9 files scanned] [9 files unchanged]"),
				err("[WebDAV][Otra] Failed to run backup task."),
				err("[WebDAV][Hetzner offsite 2] Failed to run backup task."),
				info("x" + TASK + " Backup task finished successfully. [9 files scanned] [9 files unchanged]"),
				info(TASK + " Backup task was cancelled."), info(finished), info(finished + " [9 files scanned]"),
				info(finished + " [9 files scanned] [2 files skipped]"),
				info(finished + " [9 files scanned] [9 files unchanged] [2 files skipped]"),
				info(finished + " [9 files scanned] [9 files unchanged] with warnings"),
				info(finished + " [9 files scanned] [9 files unchanged]\r"),
				line("warning", finished + " [9 files scanned] [9 files unchanged]"),
				"info 2026/12/01 03:38:12 usuario " + finished + " [9 files scanned] [9 files unchanged]\n",
				"info\t" + finished + " [9 files scanned] [9 files unchanged]\n", "\n", "\t\t\t\n");
	}

	@ParameterizedTest
	@MethodSource("ignored")
	void loDemasNoAvisaNiTapaLaCopiaSiguiente(String line) throws Exception {
		alreadyWatching();

		passWith(line, 0);
		assertThat(reports).isEmpty();

		passWith(GOOD, 0);
		assertThat(outcomes()).containsExactly(RunOutcome.SUCCESS);
	}

	@Test
	void siHayFalloYExitoEnLaMismaLecturaMandaElFallo() throws Exception {
		alreadyWatching();

		passWith(EXCEPTION + FAILED + GOOD, 0);
		passWith(GOOD + FAILED, 0);

		assertThat(outcomes()).containsExactly(RunOutcome.FAIL, RunOutcome.FAIL);
	}

	@Test
	void unaLineaAMediasNoCuentaHastaQueSeCompleta() throws Exception {
		alreadyWatching();
		int cut = GOOD.length() - 1;

		passWith(STARTED + GOOD.substring(0, cut), 0);
		assertThat(reports).isEmpty();

		passWith(GOOD.substring(cut), 0);
		assertThat(outcomes()).containsExactly(RunOutcome.SUCCESS);
	}

	@Test
	void laHoraDeLasLineasNoImporta() throws Exception {
		alreadyWatching();

		passWith(GOOD.replace("2026/12/01", "2000/01/01"), 0);

		assertThat(outcomes()).containsExactly(RunOutcome.SUCCESS);
		assertThat(reports.getFirst().finishedAt()).isAfter(Instant.now().minusSeconds(60));
	}

	@Test
	void elTextoDelRegistroNiSeEjecutaNiSeEnsena() throws Exception {
		alreadyWatching();
		Path trap = tempDir.resolve("trampa");

		Result result = passWith(err(TASK + " $(touch " + trap + ") `touch " + trap + "` a[$(touch " + trap + ")]"), 0);

		assertThat(outcomes()).containsExactly(RunOutcome.FAIL);
		assertThat(trap).doesNotExist();
		assertThat(result.output()).doesNotContain("touch", "usuario", TOKEN);
	}

	// --- no repetir un éxito viejo ---

	@Test
	void laPrimeraLecturaNoAvisaDeLoQueYaEstaba() throws Exception {
		alreadyWatching();

		passWith(GOOD, 0);

		assertThat(outcomes()).containsExactly(RunOutcome.SUCCESS);
	}

	@Test
	void unRegistroVacioTambienSirveDePuntoDePartida() throws Exception {
		nas.append("");
		pass(0);

		passWith(GOOD, 0);

		assertThat(outcomes()).containsExactly(RunOutcome.SUCCESS);
	}

	@ParameterizedTest
	@ValueSource(strings = {"reinicio", "parada", "atras", "rotado", "truncado", "cambiado", "sin estado",
			"estado vacio", "estado roto", "estado con octal"})
	void siNoSePuedeSaberSiEsNuevoNoAvisaYSigueDesdeAhi(String what) throws Exception {
		alreadyWatching();
		String state = Files.readString(nas.state());
		nas.pass(300);
		nas.append(STARTED + GOOD);
		switch (what) {
			case "reinicio" -> nas.reboot();
			case "parada" -> nas.pass(301);
			case "atras" -> nas.pass(-301);
			case "rotado" -> {
				Files.move(nas.log, tempDir.resolve("synobackup.log.1"));
				// más largo que el anterior: el tamaño no lo delata
				nas.append(STARTED.repeat(20) + GOOD);
			}
			case "truncado" -> Files.writeString(nas.log, GOOD);
			case "cambiado" ->
				Files.writeString(nas.log, Files.readString(nas.log).replaceFirst("2026/12/01", "2026/12/02"));
			case "sin estado" -> Files.delete(nas.state());
			case "estado vacio" -> Files.writeString(nas.state(), "");
			case "estado roto" -> Files.writeString(nas.state(), "a[$(touch " + tempDir.resolve("trampa") + ")] x\n");
			case "estado con octal" -> Files.writeString(nas.state(), "0" + state);
			default -> throw new IllegalArgumentException(what);
		}

		pass(0);
		assertThat(reports).isEmpty();
		assertThat(tempDir.resolve("trampa")).doesNotExist();

		passWith(GOOD, 0);
		assertThat(outcomes()).containsExactly(RunOutcome.SUCCESS);
	}

	@Test
	void unaLecturaDeHaceDiezMinutosJustosAunVale() throws Exception {
		alreadyWatching();
		nas.pass(300);

		passWith(GOOD, 0);

		assertThat(outcomes()).containsExactly(RunOutcome.SUCCESS);
	}

	@ParameterizedTest
	@ValueSource(strings = {"falta", "carpeta"})
	void sinRegistroNoAvisaYTerminaMal(String what) throws Exception {
		if (what.equals("carpeta")) {
			Files.createDirectory(nas.log);
		}

		assertThat(pass(1).output()).contains("registro");

		assertThat(reports).isEmpty();
		assertThat(nas.state()).doesNotExist();
	}

	// --- el aviso pendiente ---

	@ParameterizedTest
	@ValueSource(strings = {"SUCCESS", "FAIL"})
	void siNoLlegaLoReintentaEnLaPasadaSiguienteConSuHoraYSuRunId(RunOutcome outcome) throws Exception {
		alreadyWatching();
		unsaved = 1;

		passWith(outcome == RunOutcome.SUCCESS ? GOOD : FAILED, NOT_REPORTED);
		assertThat(reports).hasSize(1);
		passWith("", 0);
		passWith("", 0);

		assertThat(outcomes()).containsExactly(outcome, outcome);
		assertThat(reports.get(1).runId()).isEqualTo(reports.get(0).runId());
		// han pasado 300 s según el arranque y el reloj no se ha movido
		assertThat(Duration.between(reports.get(1).finishedAt(), reports.get(0).finishedAt()))
				.isBetween(Duration.ofSeconds(270), Duration.ofSeconds(300));
	}

	@Test
	void aLosQuinceMinutosLoAbandona() throws Exception {
		alreadyWatching();
		unsaved = Integer.MAX_VALUE;

		passWith(GOOD, NOT_REPORTED);
		passWith("", NOT_REPORTED);
		passWith("", NOT_REPORTED);
		assertThat(reports).hasSize(3);

		assertThat(passWith("", NOT_REPORTED).output()).contains("abandona");
		passWith("", 0);
		assertThat(reports).hasSize(3);
	}

	@Test
	void unFinalNuevoSustituyeAlPendiente() throws Exception {
		alreadyWatching();
		unsaved = 1;
		passWith(GOOD, NOT_REPORTED);

		passWith(FAILED, 0);
		passWith("", 0);

		assertThat(outcomes()).containsExactly(RunOutcome.SUCCESS, RunOutcome.FAIL);
		assertThat(reports).extracting(Report::runId).doesNotHaveDuplicates();
	}

	@Test
	void trasUnReinicioNoReintentaElPendiente() throws Exception {
		alreadyWatching();
		unsaved = 1;
		passWith(GOOD, NOT_REPORTED);

		nas.reboot();
		passWith("", 0);

		assertThat(reports).hasSize(1);
	}

	@Test
	void guardaElPendienteAntesDeEnviarloYElTokenNoVaEnLosArgumentos() throws Exception {
		alreadyWatching();

		passWith(GOOD, 0);

		assertThat(nas.stateWhenCalled()).contains(reports.getFirst().runId().toString());
		assertThat(Files.readString(nas.state())).doesNotContain(reports.getFirst().runId().toString());
		assertThat(nas.calls()).singleElement().asString().doesNotContain(TOKEN).doesNotContain("-k ")
				.contains("--cacert");
	}

	@Test
	void siNoPuedeGuardarElEstadoNoEnviaNada() throws Exception {
		alreadyWatching();
		Files.setPosixFilePermissions(nas.home, PosixFilePermissions.fromString("r-xr-xr-x"));
		try {
			passWith(GOOD, 1);
			assertThat(reports).isEmpty();
		} finally {
			Files.setPosixFilePermissions(nas.home, PosixFilePermissions.fromString("rwx------"));
		}

		passWith("", 0);
		assertThat(outcomes()).containsExactly(RunOutcome.SUCCESS);
	}

	@Test
	void siNoPuedeCrearElRunIdNoPierdeElFinal() throws Exception {
		alreadyWatching();
		Path real = Files.readSymbolicLink(nas.uuid());
		Files.delete(nas.uuid());
		passWith(FAILED, 1);
		assertThat(reports).isEmpty();

		Files.createSymbolicLink(nas.uuid(), real);
		passWith("", 0);

		assertThat(outcomes()).containsExactly(RunOutcome.FAIL);
	}

	@Test
	void elEstadoSoloLoLeeSuDuenoYNoDejaRestos() throws Exception {
		alreadyWatching();

		assertThat(PosixFilePermissions.toString(Files.getPosixFilePermissions(nas.state()))).isEqualTo("rw-------");
		try (Stream<Path> files = Files.list(nas.home)) {
			assertThat(files.map(file -> file.getFileName().toString())).containsExactlyInAnyOrder("url", "api.crt",
					ID + ".header", ID + ".lock", ID + ".state");
		}
	}

	@Test
	void conOtraEjecucionEnMarchaNoHaceNada() throws Exception {
		alreadyWatching();
		nas.append(GOOD);
		String lock = nas.home.resolve(ID + ".lock").toString();
		Process other = new ProcessBuilder("flock", lock, "-c", "echo; read x").start();
		try {
			assertThat(other.getInputStream().read()).isEqualTo('\n');
			pass(BUSY);
			assertThat(reports).isEmpty();
		} finally {
			other.getOutputStream().close();
			other.waitFor();
		}

		await().atMost(Duration.ofSeconds(5)).until(() -> !other.isAlive());
		pass(0);
		assertThat(outcomes()).containsExactly(RunOutcome.SUCCESS);
	}

	// --- argumentos y dos NAS ---

	@Test
	void elPrefijoValeConYSinElEspacioFinal() throws Exception {
		nas.append(STARTED);
		assertThat(nas.run(ID, TASK + " ").exit()).isZero();
		nas.append(GOOD);

		assertThat(nas.run(ID, TASK + " ").exit()).isZero();

		assertThat(outcomes()).containsExactly(RunOutcome.SUCCESS);
	}

	// inventado: el NAS de ahora no tiene tildes en el registro
	@ParameterizedTest
	@ValueSource(strings = {"SUCCESS", "FAIL"})
	void unaTareaConTildesSeReconoce(RunOutcome outcome) throws Exception {
		String task = "[WebDAV][Copia de Íñigo]";
		nas.append(STARTED);
		assertThat(nas.run(ID, task).exit()).isZero();
		nas.append(outcome == RunOutcome.SUCCESS ? GOOD.replace(TASK, task) : err(task + " No se encontró la ñ."));

		assertThat(nas.run(ID, task).exit()).isZero();

		assertThat(outcomes()).containsExactly(outcome);
	}

	@Test
	void malLlamadoNoHaceNada() throws Exception {
		nas.append(STARTED);
		for (String[] arguments : new String[][]{{}, {ID}, {ID, ""}, {ID, "Hetzner offsite"}, {ID, "[WebDAV]"},
				{ID, "[WebDAV][Hetzner"}, {ID, TASK, "de mas"}, {"../" + ID, TASK}, {"", TASK}, {"MAYUS", TASK}}) {
			Result result = nas.run(arguments);
			assertThat(result.exit()).as(String.join("|", arguments) + result.output()).isEqualTo(USAGE);
			assertThat(result.output()).contains("Uso:");
		}
		assertThat(nas.state()).doesNotExist();
	}

	@Test
	void dosNasConElMismoScriptAvisanCadaUnoDeLoSuyo() throws Exception {
		String otherTask = "[Synology C2][Casa de los padres]";
		alreadyWatching();
		otherNas.append(STARTED);
		assertThat(otherNas.run(OTHER_ID, otherTask).exit()).isZero();

		passWith(FAILED, 0);
		otherNas.append(GOOD.replace(TASK, otherTask));
		assertThat(otherNas.run(OTHER_ID, otherTask).exit()).isZero();

		assertThat(reports).extracting(Report::job).containsExactly(ID, OTHER_ID);
		assertThat(outcomes()).containsExactly(RunOutcome.FAIL, RunOutcome.SUCCESS);
	}
}
