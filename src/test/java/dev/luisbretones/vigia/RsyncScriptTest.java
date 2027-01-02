package dev.luisbretones.vigia;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import dev.luisbretones.vigia.support.RsyncFixture;
import dev.luisbretones.vigia.support.RsyncHost;
import dev.luisbretones.vigia.support.RsyncHost.Result;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * La copia con rsync: un origen vacío, sin montar, equivocado o que cambia a
 * mitad nunca borra ni pisa lo que ya estaba copiado.
 */
class RsyncScriptTest extends RsyncFixture {

	private static final int NOT_REPORTED = 2;
	private static final int USAGE = 64;
	private static final int BUSY = 75;

	/** Además, ni siquiera llega a llamar a rsync. */
	private void rejected(Result result) throws IOException {
		failsWithoutTouchingTheTarget(result);
		assertThat(host.calls()).isEmpty();
	}

	private void shell(String command) throws IOException {
		ProcessBuilder builder = new ProcessBuilder("/bin/bash", "-c", command);
		builder.environment().putAll(Map.of("ORIGEN", source, "DESTINO", target));
		try {
			assertThat(builder.start().waitFor()).isZero();
		} catch (InterruptedException e) {
			throw new IllegalStateException(e);
		}
	}

	private Process startWaiting(String... arguments) throws IOException {
		Process process = host.waitIn(1).start(arguments);
		await().atMost(Duration.ofSeconds(20)).until(() -> host.waitingRsync() != null);
		return process;
	}

	// --- una copia buena ---

	@Test
	void sinMaximoCopiaLoNuevoYLoCambiadoYNoBorraNada() throws IOException {
		changeSource();

		Result result = host.run(ID, source, target);

		assertThat(result.exit()).as(result.output()).isZero();
		assertThat(finals()).containsExactly("SUCCESS");
		assertThat(host.target.resolve("a.txt")).hasContent("contenido cambiado");
		assertThat(host.target.resolve("nuevo.txt")).hasContent("archivo nuevo");
		assertThat(host.target.resolve("viejo.txt")).hasContent("solo queda aquí");
		assertThat(host.target.resolve("años 90/viejo 2.txt")).hasContent("este también");
		assertThat(host.calls()).singleElement().asString().doesNotContain("--delete");
	}

	@Test
	void lasMarcasNiSeCopianNiSeBorran() throws IOException {
		assertThat(host.run(ID, source, target, "2").exit()).isZero();

		assertThat(host.target.resolve(SOURCE_MARK)).doesNotExist();
		assertThat(host.target.resolve(TARGET_MARK)).hasContent(ID);
		assertThat(host.source.resolve(SOURCE_MARK)).hasContent(ID);
	}

	@Test
	void conTantosBorradosComoElMaximoCopiaYBorra() throws IOException {
		changeSource();

		Result result = host.run(ID, source, target, "2");

		assertThat(result.exit()).as(result.output()).isZero();
		assertThat(finals()).containsExactly("SUCCESS");
		assertThat(host.target.resolve("viejo.txt")).doesNotExist();
		assertThat(host.target.resolve("años 90/viejo 2.txt")).doesNotExist();
		assertThat(host.target.resolve("años 90/d e.txt")).hasContent("dato bueno de años 90/d e.txt");
		assertThat(host.target.resolve("nuevo.txt")).hasContent("archivo nuevo");
		assertThat(host.calls()).last().asString().contains("--max-delete=2").doesNotContain("--ignore-errors");
	}

	@Test
	void conUnBorradoMasQueElMaximoNoCopiaNiBorraNada() throws IOException {
		changeSource();

		failsWithoutTouchingTheTarget(host.run(ID, source, target, "1"));
	}

	// la línea falsa de un nombre no se cuenta como borrado ni lo esconde
	@Test
	void unNombreConSaltoDeLineaNoEnganaAlRecuento() throws IOException {
		write(host.target.resolve("x\n*deleting   y"), "uno más");
		before = RsyncHost.snapshot(host.target);

		failsWithoutTouchingTheTarget(host.run(ID, source, target, "2"));
		assertThat(host.run(ID, source, target, "3").exit()).isZero();
	}

	// --- origen o destino que no son ---

	@ParameterizedTest
	@ValueSource(strings = {"rm \"$ORIGEN/.vigia-origen\"", "rm \"$DESTINO/.vigia-destino\"",
			"echo otro-trabajo > \"$ORIGEN/.vigia-origen\"", "echo otro-trabajo > \"$DESTINO/.vigia-destino\"",
			": > \"$ORIGEN/.vigia-origen\"", ": > \"$DESTINO/.vigia-destino\"",
			"echo rsync-fotos-2 > \"$ORIGEN/.vigia-origen\"",
			"rm \"$ORIGEN/.vigia-origen\"; mkdir \"$ORIGEN/.vigia-origen\"",
			// sin montar: la carpeta está, pero vacía
			"rm -r \"$ORIGEN\"; mkdir \"$ORIGEN\"", "rm -r \"$ORIGEN\"",
			// montado y con su marca, pero sin datos
			"cd \"$ORIGEN\" && rm -r *", "cd \"$ORIGEN\" && rm -r * && mkdir -p solo/carpetas"})
	void unOrigenOUnDestinoDudosoNoSeCopia(String change) throws IOException {
		changeSource();
		shell(change);
		before = RsyncHost.snapshot(host.target);

		rejected(host.run(ID, source, target, "1000"));
	}

	@Test
	void unDestinoSinMontarNoSeLlenaNiSeCrea() throws IOException {
		Path unmounted = Files.createDirectory(tempDir.resolve("vacia"));
		Path missing = tempDir.resolve("no-existe");

		assertThat(host.run(ID, source, unmounted.toString()).exit()).isEqualTo(1);
		assertThat(host.run(ID, source, missing.toString()).exit()).isEqualTo(1);

		assertThat(unmounted).isEmptyDirectory();
		assertThat(missing).doesNotExist();
		assertThat(finals()).containsExactly("FAIL", "FAIL");
		assertThat(host.calls()).isEmpty();
	}

	// copiaría lo viejo encima de lo nuevo
	@Test
	void conElOrigenYElDestinoCambiadosNoCopia() throws IOException {
		changeSource();
		Map<String, String> original = RsyncHost.snapshot(host.source);

		rejected(host.run(ID, target, source, "1000"));

		assertThat(RsyncHost.snapshot(host.source)).isEqualTo(original);
	}

	@ParameterizedTest
	@CsvSource({"mis datos,mi copia", "/ORIGEN,mi copia", "mis datos,/DESTINO", "/ORIGEN,/ORIGEN", "/ORIGEN,/ORIGEN/",
			"/ORIGEN,/ORIGEN/dentro", "/DESTINO/dentro,/DESTINO", "/ORIGEN,/enlace", "/ORIGEN,/enlace/dentro",
			"/,/DESTINO", "/ORIGEN,nas:/copia", "'',/DESTINO", "/ORIGEN,''"})
	void unasRutasQueNoValenNoSeCopian(String from, String to) throws IOException {
		Files.createSymbolicLink(tempDir.resolve("enlace"), host.source);
		// con todas las marcas puestas: lo que se rechaza es la ruta
		for (Path folder : List.of(host.source, host.target, host.source.resolve("dentro"),
				host.target.resolve("dentro"))) {
			write(folder.resolve(SOURCE_MARK), ID);
			write(folder.resolve(TARGET_MARK), ID);
			write(folder.resolve("dato"), "dato");
		}
		before = RsyncHost.snapshot(host.target);
		Map<String, String> original = RsyncHost.snapshot(host.source);

		rejected(host.run(ID, path(from), path(to), "1000"));

		assertThat(RsyncHost.snapshot(host.source)).isEqualTo(original);
	}

	private String path(String written) {
		return written.replace("/ORIGEN", source).replace("/DESTINO", target).replace("/enlace", tempDir + "/enlace");
	}

	// --- argumentos ---

	@ParameterizedTest
	@ValueSource(strings = {"", "0", "-1", "10 ", "1e9", "--ignore-errors", "99999999999999999999",
			"a[$(touch pwned)]"})
	void unMaximoQueNoValeNoCopia(String max) throws IOException {
		rejected(host.run(ID, source, target, max));

		assertThat(Path.of("pwned")).doesNotExist();
	}

	// una opción de rsync, o una ruta con espacios sin comillas
	@Test
	void unArgumentoDeMasODeMenosNoCopia() throws IOException {
		rejected(host.run(ID, source, target, "1000", "--delete-excluded"));
		reports.clear();
		rejected(host.run(ID, source));
	}

	@ParameterizedTest
	@ValueSource(strings = {"", "../otro", "-rf", "Mayusculas"})
	void unIdQueNoValeNoHaceNada(String id) throws IOException {
		assertThat(host.run(id, source, target).exit()).isEqualTo(USAGE);

		assertThat(reports).isEmpty();
		assertThat(host.calls()).isEmpty();
	}

	@Test
	void sinRsyncAvisaDelFallo() throws IOException {
		host.removeRsync();

		failsWithoutTouchingTheTarget(host.run(ID, source, target));
	}

	// --- los códigos de rsync ---

	@ParameterizedTest
	// en el ensayo, al copiar, en el segundo recuento y al borrar
	@ValueSource(strings = {"23", "30", "24,24", "0,23", "0,25", "0,30", "0,11", "0,24,24", "0,0,23", "0,0,0,30",
			"0,0,0,23"})
	void cualquierCodigoMaloEsUnFalloYNoBorra(String codes) throws IOException {
		failsWithoutTouchingTheTarget(host.codes(codes).run(ID, source, target, "1000"));
	}

	@ParameterizedTest
	@ValueSource(strings = {"23", "25", "30", "24,23", "24,24"})
	void sinBorradoTambienEsUnFallo(String codes) throws IOException {
		failsWithoutTouchingTheTarget(host.codes(codes).run(ID, source, target));

		assertThat(host.calls()).hasSize(codes.split(",").length);
	}

	@Test
	void unArchivoQueDesapareceSeReintentaUnaVez() throws IOException {
		changeSource();

		Result result = host.during(1, "rm \"$ORIGEN/c.txt\"").run(ID, source, target);

		assertThat(result.exit()).as(result.output()).isZero();
		assertThat(finals()).containsExactly("SUCCESS");
		assertThat(host.calls()).hasSize(2);
		assertThat(host.target.resolve("nuevo.txt")).hasContent("archivo nuevo");
	}

	// --- algo cambia a mitad ---

	@ParameterizedTest
	@ValueSource(strings = {
			// se desmonta: la ruta pasa a ser una carpeta vacía
			"mv \"$ORIGEN\" \"$ORIGEN-disco\"; mkdir \"$ORIGEN\"", "rm -r \"$ORIGEN\"; mkdir \"$ORIGEN\"",
			// otro disco, con otra marca
			"mv \"$ORIGEN\" \"$ORIGEN-disco\"; mkdir \"$ORIGEN\"; echo otro > \"$ORIGEN/.vigia-origen\"; echo x > \"$ORIGEN/x\"",
			"rm \"$ORIGEN/.vigia-origen\"", "rm \"$DESTINO/.vigia-destino\"",
			// alguien vacía el origen, o casi, sin tocar la marca
			"cd \"$ORIGEN\" && rm -r *", "cd \"$ORIGEN\" && rm -r años* b.txt c.txt"})
	void siElOrigenCambiaMientrasCopiaNoBorraNada(String change) throws IOException {
		before.remove(change.contains("$DESTINO") ? TARGET_MARK : "");

		// 1 es el ensayo y 2 la copia
		Result result = host.during(2, change).run(ID, source, target, "4");

		assertThat(result.exit()).as(result.output()).isEqualTo(1);
		assertThat(finals()).containsExactly("FAIL");
		Map<String, String> after = RsyncHost.snapshot(host.target);
		// quitar la marca cambia la fecha de la propia carpeta
		before.remove("");
		after.remove("");
		assertThat(after).isEqualTo(before);
	}

	@Test
	void siElDestinoSeDesmontaMientrasCopiaNoEscribeDebajo() throws IOException {
		changeSource();

		Result result = host.during(1, "mv \"$DESTINO\" \"$DESTINO-disco\"; mkdir \"$DESTINO\"").run(ID, source,
				target);

		assertThat(result.exit()).as(result.output()).isEqualTo(1);
		assertThat(finals()).containsExactly("FAIL");
		assertThat(host.target).isEmptyDirectory();
		assertThat(Path.of(target + "-disco", "viejo.txt")).hasContent("solo queda aquí");
	}

	// la carpeta que se comprobó es la que se usa, aunque la ruta ya lleve a otra
	@Test
	void siElOrigenSeDesmontaMientrasBorraSoloFaltaLoQueYaFaltaba() throws IOException {
		Result result = host.during(4, "mv \"$ORIGEN\" \"$ORIGEN-disco\"; mkdir \"$ORIGEN\"").run(ID, source, target,
				"2");

		assertThat(result.exit()).as(result.output()).isEqualTo(1);
		assertThat(finals()).containsExactly("FAIL");
		for (String name : List.of("a.txt", "b.txt", "c.txt", "años 90/d e.txt")) {
			assertThat(host.target.resolve(name)).hasContent("dato bueno de " + name);
		}
	}

	@Test
	void siCambiaMientrasCopiaSinBorradoTambienEsUnFallo() throws IOException {
		failsWithoutTouchingTheTarget(
				host.during(1, "mv \"$ORIGEN\" \"$ORIGEN-disco\"; mkdir \"$ORIGEN\"").run(ID, source, target));
	}

	// --- señales, avisos y dos a la vez ---

	@Test
	void unaSenalParaRsyncYAvisaDelFallo() throws IOException, InterruptedException {
		Process process = startWaiting(ID, source, target);
		long rsync = host.waitingRsync();

		assertThat(new ProcessBuilder("kill", "-TERM", Long.toString(process.pid())).start().waitFor()).isZero();
		Result result = host.finish(process);

		assertThat(result.exit()).as(result.output()).isEqualTo(143);
		assertThat(finals()).containsExactly("FAIL");
		assertThat(ProcessHandle.of(rsync).filter(ProcessHandle::isAlive)).isEmpty();
		assertThat(RsyncHost.snapshot(host.target)).isEqualTo(before);
	}

	@Test
	void avisaDelInicioYDelFinalConElMismoRunId() throws IOException {
		Process process = startWaiting(ID, source, target);
		await().atMost(Duration.ofSeconds(20)).until(() -> reports.size() == 1);
		host.letItFinish();

		Result result = host.finish(process);

		assertThat(result.exit()).as(result.output()).isZero();
		assertThat(reports).extracting(Report::what).containsExactly("START", "SUCCESS");
		assertThat(reports).extracting(Report::runId).containsOnly(reports.getFirst().runId());
		assertThat(result.output()).doesNotContain(TOKEN);
	}

	@Test
	void conVigiaApagadaCopiaIgualYNoDejaNadaQueFreneALaSiguiente() throws IOException {
		changeSource();
		server.stop();

		Result result = host.run(ID, source, target);

		assertThat(result.exit()).as(result.output()).isEqualTo(NOT_REPORTED);
		assertThat(host.target.resolve("nuevo.txt")).hasContent("archivo nuevo");
		assertThat(host.run(ID, source, target).exit()).isEqualTo(NOT_REPORTED);
	}

	@Test
	void laSegundaALaVezSeRetiraSinTocarNada() throws IOException {
		Process first = startWaiting(ID, source, target);

		Result second = host.run(ID, source, target, "1000");

		assertThat(second.exit()).as(second.output()).isEqualTo(BUSY);
		assertThat(finals()).isEmpty();
		assertThat(host.calls()).hasSize(1);
		assertThat(RsyncHost.snapshot(host.target)).isEqualTo(before);
		host.letItFinish();
		assertThat(host.finish(first).exit()).isZero();
		assertThat(finals()).containsExactly("SUCCESS");
	}
}
