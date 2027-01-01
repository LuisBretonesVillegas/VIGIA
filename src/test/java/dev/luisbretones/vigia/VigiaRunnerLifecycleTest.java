package dev.luisbretones.vigia;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;

import com.sun.net.httpserver.HttpServer;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.DefaultApplicationArguments;
import org.springframework.mock.env.MockEnvironment;

import dev.luisbretones.vigia.support.TestPostgres;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalStateException;
import static org.awaitility.Awaitility.await;

class VigiaRunnerLifecycleTest {

	@TempDir
	Path tempDir;

	private final AtomicInteger requests = new AtomicInteger();
	private HttpServer web;
	private VigiaRunner runner;

	@BeforeEach
	void preparar() throws IOException {
		web = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
		web.createContext("/", exchange -> {
			requests.incrementAndGet();
			exchange.sendResponseHeaders(200, -1);
			exchange.close();
		});
		web.start();
		Path config = Files.writeString(tempDir.resolve("checks.yml"), """
				checks:
				  - name: web
				    type: http
				    target: http://127.0.0.1:%d/
				    interval_seconds: 1
				    failures_before_alert: 3
				""".formatted(web.getAddress().getPort()));
		TestPostgres database = TestPostgres.migratedDatabase();
		runner = new VigiaRunner(new MockEnvironment().withProperty("vigia.config", config.toString()),
				Flyway.configure().dataSource(database.app()).load(), database.app());
	}

	@AfterEach
	void parar() {
		runner.destroy();
		web.stop(0);
	}

	@Test
	void siLoParanMientrasEsperabaALaBaseNoEmpiezaAVigilar() {
		runner.destroy();

		assertThatIllegalStateException().isThrownBy(() -> runner.run(new DefaultApplicationArguments()));

		assertThat(requests).hasValue(0);
	}

	@Test
	void alPararDejaDeVigilar() {
		runner.run(new DefaultApplicationArguments());
		await().atMost(Duration.ofSeconds(5)).until(() -> requests.get() >= 1);

		runner.destroy();

		// el intervalo es de 1 s: en 1,5 s sin parar habría otra petición
		AtomicInteger last = new AtomicInteger(-1);
		await().during(Duration.ofMillis(1500)).atMost(Duration.ofSeconds(4))
				.until(() -> last.getAndSet(requests.get()) == requests.get());
	}
}
