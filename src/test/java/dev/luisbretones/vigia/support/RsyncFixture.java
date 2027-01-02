package dev.luisbretones.vigia.support;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.io.TempDir;

import dev.luisbretones.vigia.api.ApiSettings;
import dev.luisbretones.vigia.api.CheckinReceiver;
import dev.luisbretones.vigia.api.CheckinServer;
import dev.luisbretones.vigia.api.TokenHash;
import dev.luisbretones.vigia.job.RunOutcome;
import dev.luisbretones.vigia.job.SaveResult;
import dev.luisbretones.vigia.support.RsyncHost.Result;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Una copia de rsync ya hecha, con sus marcas, y una API que apunta los avisos.
 */
public abstract class RsyncFixture {

	protected static final String ID = "rsync-fotos";
	protected static final String TOKEN = "a1".repeat(32);
	protected static final String SOURCE_MARK = ".vigia-origen";
	protected static final String TARGET_MARK = ".vigia-destino";

	protected record Report(UUID runId, String what) {
	}

	@TempDir
	protected Path tempDir;

	protected final List<Report> reports = new CopyOnWriteArrayList<>();
	protected CheckinServer server;
	protected RsyncHost host;
	protected String source;
	protected String target;
	protected Map<String, String> before;

	@BeforeEach
	void preparar() throws IOException {
		TestCertificate certificate = TestCertificate.shared();
		int port = ApiClient.freePort();
		Map<String, String> properties = Map.of("vigia.api.address", "127.0.0.1", "vigia.api.port",
				Integer.toString(port), "vigia.api.cert", certificate.writeCert(tempDir).toString(), "vigia.api.key",
				certificate.writeKey(tempDir).toString());
		CheckinReceiver receiver = new CheckinReceiver() {
			@Override
			public SaveResult receive(String jobId, UUID runId, RunOutcome outcome, Instant finishedAt) {
				reports.add(new Report(runId, outcome.name()));
				return SaveResult.NEW;
			}

			@Override
			public void start(String jobId, UUID runId) {
				reports.add(new Report(runId, "START"));
			}
		};
		server = new CheckinServer(ApiSettings.from(properties::get).orElseThrow(),
				Map.of(ID, new TokenHash(ApiClient.sha256(TOKEN))), receiver, Clock.systemUTC());
		server.open();
		host = new RsyncHost(tempDir, ID, port, TOKEN, certificate.certPem());
		source = host.source.toString();
		target = host.target.toString();

		// una copia ya hecha, más dos archivos que solo quedan en el destino
		for (Path folder : List.of(host.source, host.target)) {
			for (String name : List.of("a.txt", "b.txt", "c.txt", "años 90/d e.txt")) {
				write(folder.resolve(name), "dato bueno de " + name);
			}
		}
		write(host.target.resolve("viejo.txt"), "solo queda aquí");
		write(host.target.resolve("años 90/viejo 2.txt"), "este también");
		write(host.source.resolve(SOURCE_MARK), ID + "\n");
		write(host.target.resolve(TARGET_MARK), ID + "\n");
		before = RsyncHost.snapshot(host.target);
	}

	@AfterEach
	void cerrar() throws IOException {
		host.letItFinish();
		server.stop();
	}

	protected static void write(Path file, String content) throws IOException {
		Files.createDirectories(file.getParent());
		Files.writeString(file, content);
		Files.setLastModifiedTime(file, FileTime.from(Instant.parse("2027-01-01T00:00:00Z")));
	}

	protected void changeSource() throws IOException {
		write(host.source.resolve("a.txt"), "contenido cambiado");
		write(host.source.resolve("nuevo.txt"), "archivo nuevo");
	}

	protected List<String> finals() {
		return reports.stream().map(Report::what).filter(what -> !what.equals("START")).toList();
	}

	protected void failsWithoutTouchingTheTarget(Result result) throws IOException {
		assertThat(result.exit()).as(result.output()).isEqualTo(1);
		assertThat(finals()).containsExactly("FAIL");
		assertThat(RsyncHost.snapshot(host.target)).isEqualTo(before);
	}

}
