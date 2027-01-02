package dev.luisbretones.vigia.support;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

/**
 * Un nodo de Proxmox con el hook de deploy/ instalado. vzdump es un doble que
 * llama al hook como el de verdad: sin entorno, leyendo su salida hasta que se
 * cierra y sin tiempo máximo, y que no hace la copia si el hook no termina con
 * 0. Curl y setsid son los de verdad; logger apunta en un archivo.
 */
public final class BackupNode {

	// los mismos pasos que PVE::Cmd::run; una fase es "fase" o "fase:vmid"
	private static final String VZDUMP = """
			use strict;
			use IPC::Open3;
			use Symbol 'gensym';
			my ($hook, @steps) = @ARGV;
			$| = 1;
			for my $step (@steps) {
				if ($step =~ /^espera=(.*)/) { select(undef, undef, undef, 0.05) until -e $1; next; }
				if ($step =~ /^apunta=(.*)/) { open(my $f, '>', $1) or die; next; }
				if ($step eq 'muere') { kill 9, $$; }
				my ($phase, $vmid) = split /:/, $step;
				local %ENV;
				$ENV{LC_ALL} = 'C';
				my $err = gensym;
				my $pid = open3(my $in, my $out, $err, $hook, $phase, defined($vmid) ? ('snapshot', $vmid) : ());
				close $in;
				my $text = join '', <$out>, <$err>;
				waitpid($pid, 0);
				print "SALIDA DEL HOOK: $text\\n" if length $text;
				if ($?) { print "HOOK ROTO en $phase: $?\\n"; exit 1; }
			}
			print "COPIA HECHA\\n";
			""";

	public record Result(int exit, String output, Duration took) {
	}

	public final Path home;
	/** Donde el hook deja sus apuntes. */
	public final Path run;
	public final Path scripts;
	private final Path root;
	private final Path hook;
	private final Path log;
	private int backups;

	public BackupNode(Path root, String id, int minGuests, int port, String token, String certPem) throws IOException {
		this.root = root;
		home = Files.createDirectory(root.resolve("vigia-home"));
		run = root.resolve("run");
		log = root.resolve("registro");
		scripts = Files.createDirectory(root.resolve("sbin"));
		Path bin = Files.createDirectory(root.resolve("bin"));
		Files.writeString(home.resolve("url"), "https://127.0.0.1:" + port + "\n");
		Files.writeString(home.resolve("api.crt"), certPem);
		Files.writeString(home.resolve(id + ".header"), "Authorization: Bearer " + token + "\n");
		Files.writeString(log, "");
		Files.writeString(root.resolve("vzdump.pl"), VZDUMP);
		executable(bin.resolve("logger"), "#!/bin/bash\ncat >> '" + log + "'\n");
		for (String script : List.of("vigia-job.sh", "vigia-vzdump.sh")) {
			Files.copy(Path.of("deploy", script), scripts.resolve(script));
		}
		hook = root.resolve("hook");
		String example = Files.readString(Path.of("deploy", "vigia-vzdump-hook.example"));
		String environment = "export VIGIA_HOME='" + home + "' VIGIA_RUN='" + run
				+ "' VIGIA_RETRY_FOR=3 VIGIA_RETRY_EVERY=1 PATH='" + bin + ":/usr/bin:/bin'\n";
		executable(hook,
				example.replaceFirst("(?m)^id=.*$", "id=" + id)
						.replaceFirst("(?m)^min_guests=.*$", environment + "min_guests=" + minGuests)
						.replace("/usr/local/sbin/", scripts + "/"));
	}

	private static void executable(Path file, String content) throws IOException {
		Files.writeString(file, content);
		Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rwxr-xr-x"));
	}

	public Process start(String... steps) throws IOException {
		List<String> command = new ArrayList<>(
				List.of("/usr/bin/perl", root.resolve("vzdump.pl").toString(), hook.toString()));
		command.addAll(List.of(steps));
		return new ProcessBuilder(command).redirectErrorStream(true)
				.redirectOutput(root.resolve("salida-" + ++backups).toFile()).start();
	}

	public Result backup(String... steps) throws IOException {
		long start = System.nanoTime();
		Process process = start(steps);
		int exit = finish(process);
		return new Result(exit, Files.readString(root.resolve("salida-" + backups)),
				Duration.ofNanos(System.nanoTime() - start));
	}

	public int finish(Process process) {
		try {
			if (!process.waitFor(60, TimeUnit.SECONDS)) {
				throw new IllegalStateException("vzdump no termina");
			}
			return process.exitValue();
		} catch (InterruptedException e) {
			throw new IllegalStateException(e);
		} finally {
			process.destroyForcibly();
		}
	}

	/** Un archivo con el que un test hace avanzar a vzdump, o sabe por dónde va. */
	public Path signal(String name) {
		return root.resolve("senal-" + name);
	}

	/** Lo que el emisor ha dejado en el registro del sistema. */
	public String log() {
		try {
			return Files.readString(log);
		} catch (IOException e) {
			throw new UncheckedIOException(e);
		}
	}

	public List<String> notes() {
		if (!Files.isDirectory(run)) {
			return List.of();
		}
		try (Stream<Path> files = Files.list(run)) {
			return files.map(f -> f.getFileName().toString()).sorted().toList();
		} catch (IOException e) {
			throw new UncheckedIOException(e);
		}
	}
}
