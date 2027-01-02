package dev.luisbretones.vigia.support;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/**
 * El NAS: ejecuta el script de deploy/ con bash y curl de verdad. El registro y
 * el reloj de arranque son archivos de la prueba. El doble de curl apunta sus
 * argumentos y el estado guardado en ese momento, y llama al de verdad.
 */
public final class HyperBackupHost {

	private static final String CURL = """
			#!/bin/bash
			printf '%s\\n' "$*" >> "$APUNTES"
			cat "$VIGIA_HOME"/*.state > "$APUNTES.estado"
			exec /usr/bin/curl "$@"
			""";

	public record Result(int exit, String output) {
	}

	public final Path home;
	// con espacio: una ruta sin comillas en el script se rompería
	public final Path log;
	private final String id;
	private final Path proc;
	private final Path notes;
	private final Path output;
	private final Map<String, String> environment = new TreeMap<>();
	private long uptime = 26278;

	public HyperBackupHost(Path root, String id, int port, String token, String certPem) throws IOException {
		this.id = id;
		home = Files.createDirectories(root.resolve("vigia-home"));
		log = root.resolve("registro del nas.log");
		proc = root.resolve("proc");
		notes = Files.writeString(root.resolve("apuntes"), "");
		output = root.resolve("salida");
		Files.createDirectories(proc.resolve("sys/kernel/random"));
		Files.createSymbolicLink(uuid(), Path.of("/proc/sys/kernel/random/uuid"));
		reboot();
		Files.writeString(home.resolve("url"), "https://127.0.0.1:" + port + "\n");
		Files.writeString(home.resolve("api.crt"), certPem);
		Files.writeString(home.resolve(id + ".header"), "Authorization: Bearer " + token + "\n");
		Path bin = Files.createDirectory(root.resolve("bin"));
		Files.setPosixFilePermissions(Files.writeString(bin.resolve("curl"), CURL),
				PosixFilePermissions.fromString("rwxr-xr-x"));
		environment.put("PATH", bin + ":/usr/bin:/bin");
		environment.put("HOME", home.toString());
		environment.put("VIGIA_HOME", home.toString());
		environment.put("VIGIA_PROC", proc.toString());
		environment.put("VIGIA_HYPERBACKUP_LOG", log.toString());
		// el script tiene que hacer un solo intento, diga lo que diga el entorno
		environment.put("VIGIA_RETRY_FOR", "3");
		environment.put("VIGIA_RETRY_EVERY", "1");
		environment.put("APUNTES", notes.toString());
	}

	/** De donde sale el run_id. */
	public Path uuid() {
		return proc.resolve("sys/kernel/random/uuid");
	}

	/** Otro arranque. Los segundos encendido no cambian: solo lo delata el id. */
	public void reboot() throws IOException {
		Files.writeString(proc.resolve("sys/kernel/random/boot_id"), UUID.randomUUID() + "\n");
		pass(0);
	}

	/** Pasan esos segundos desde el arranque, sin tocar la hora. */
	public void pass(long seconds) throws IOException {
		uptime += seconds;
		Files.writeString(proc.resolve("uptime"), uptime + ".37 1000.00\n");
	}

	public void append(String text) throws IOException {
		Files.writeString(log, text, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
	}

	public Path state() {
		return home.resolve(id + ".state");
	}

	public Result run(String... arguments) throws IOException, InterruptedException {
		List<String> command = new ArrayList<>(
				List.of("/bin/bash", Path.of("deploy", "vigia-hyperbackup.sh").toAbsolutePath().toString()));
		command.addAll(List.of(arguments));
		ProcessBuilder builder = new ProcessBuilder(command).redirectErrorStream(true).redirectOutput(output.toFile());
		builder.environment().clear();
		builder.environment().putAll(environment);
		Process process = builder.start();
		try {
			if (!process.waitFor(60, TimeUnit.SECONDS)) {
				throw new IllegalStateException("el script no termina");
			}
			return new Result(process.exitValue(), Files.readString(output));
		} finally {
			process.destroyForcibly();
		}
	}

	/** Las llamadas a curl, con sus argumentos. */
	public List<String> calls() throws IOException {
		return Files.readAllLines(notes);
	}

	/** Lo que había guardado al hacer la última llamada. */
	public String stateWhenCalled() throws IOException {
		return Files.readString(Path.of(notes + ".estado"));
	}
}
