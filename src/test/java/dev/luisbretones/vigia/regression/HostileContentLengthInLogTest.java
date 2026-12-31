package dev.luisbretones.vigia.regression;

import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.time.Duration;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

import dev.luisbretones.vigia.config.CheckDefinition;
import dev.luisbretones.vigia.config.CheckType;
import dev.luisbretones.vigia.scheduler.CheckScheduler;
import dev.luisbretones.vigia.support.InMemoryStateStore;
import dev.luisbretones.vigia.support.RecordingNotifier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * Un Content-Length que no es un número hacía fallar al cliente HTTP con el
 * texto del servicio en la traza, que llegaba al log entera y sin limpiar.
 */
@ExtendWith(OutputCaptureExtension.class)
class HostileContentLengthInLogTest {

	private static final int MAX_LINE = 1000;

	@Test
	void unContentLengthHostilNoEnsuciaNiLlenaElLog(CapturedOutput output) throws Exception {
		try (ServerSocket server = new ServerSocket(0, 5, InetAddress.getByName("127.0.0.1"))) {
			CheckScheduler scheduler = new CheckScheduler(new RecordingNotifier(), new InMemoryStateStore(),
					Executors.newScheduledThreadPool(1));
			scheduler.start(List.of(new CheckDefinition("web", CheckType.HTTP,
					"http://127.0.0.1:" + server.getLocalPort() + "/", 3600, 3)), Map.of());
			try (Socket client = server.accept()) {
				client.getInputStream().read();
				String hostile = "HTTP/1.1 200 OK\r\nContent-Length: \u009b2J" + "A".repeat(20_000) + "\r\n\r\n";
				client.getOutputStream().write(hostile.getBytes(StandardCharsets.ISO_8859_1));
				client.getOutputStream().flush();
				await().atMost(Duration.ofSeconds(10)).until(() -> output.getAll().contains("check 'web' -> FALLO"));
			} finally {
				scheduler.stop();
			}
		}

		List<String> lines = output.getAll().lines().filter(line -> line.contains("check 'web' ->")).toList();
		assertThat(lines).hasSize(1);
		assertThat(output.getAll()).doesNotContain("\u009b");
		assertThat(output.getAll().lines()).allSatisfy(line -> assertThat(line.length()).isLessThanOrEqualTo(MAX_LINE));
	}
}
