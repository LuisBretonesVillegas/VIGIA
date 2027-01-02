package dev.luisbretones.vigia.support;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

/**
 * El equipo que copia con rsync: ejecuta el script de deploy/ con bash y curl
 * de verdad. rsync es un doble, porque aquí no está instalado. Copia y borra de
 * verdad, no admite opciones que no conoce e imita lo peligroso: un 24 no frena
 * el borrado, un 23 sí, y al llegar a --max-delete ya ha borrado hasta ahí.
 */
public final class RsyncHost {

	private static final String RSYNC = """
			#!/usr/bin/perl
			use strict; use warnings; use File::Find; use File::Copy 'cp';
			my $notes = $ENV{APUNTES};
			open(my $log, '>>', $notes) or die; print $log "rsync @ARGV\\n"; close $log;
			open($log, '<', $notes) or die; my $call = grep { /^rsync / } <$log>; close $log;
			my (%on, %skip, $max, @paths);
			for (@ARGV) {
				if (/^(-a|-n|-i|--delete|--delete-delay|--existing|--ignore-existing)$/) { $on{$1} = 1 }
				elsif (/^--max-delete=(\\d+)$/) { $max = $1 }
				elsif (m{^--exclude=/([^/]+)$}) { $skip{$1} = 1 }
				elsif (m{^/.*/$}) { push @paths, $_ }
				else { print STDERR "rsync: $_: unknown option\\n"; exit 1 }
			}
			exit 1 unless @paths == 2 && $on{-a};
			my ($from, $to) = @paths;
			sub tree {
				my ($top, %found) = (shift);
				find({ no_chdir => 1, wanted => sub {
					my $path = substr($_, length "$top.");
					$path =~ s{^/}{};
					$found{$path} = 1 if length $path && !$skip{$path};
				} }, "$top.");
				return \\%found;
			}
			my $vanished = 0;
			my $code = (split /,/, $ENV{CODIGOS} // '')[$call - 1] || 0;
			my $source = tree($from);
			if (($ENV{A_MITAD} // '') =~ /^(\\d+):(.*)/s && $1 == $call) { system('/bin/bash', '-c', $2) == 0 or die }
			if (($ENV{ESPERA} // 0) == $call) {
				open(my $pid, '>', "$notes.pid") or die; print $pid $$; close $pid;
				for (1 .. 600) { last if -e "$notes.sigue"; select(undef, undef, undef, 0.1) }
			}
			exit $code if $code && $code != 23 && $code != 24;
			for my $path (sort keys %$source) {
				my ($in, $out) = ("$from$path", "$to$path");
				if (!lstat $in) { $vanished = 1; next }
				my $exists = lstat $out;
				next if $exists ? $on{'--ignore-existing'} : $on{'--existing'};
				if (-d $in) {
					# un archivo o un enlace con el nombre de una carpeta se quita, aun sin --delete
					if ($exists && (-l $out || !-d $out)) { $on{-n} or unlink $out or die; $exists = 0 }
					mkdir $out or die unless $exists || $on{-n}; next
				}
				if ($exists && -d $out) { print STDERR "cannot delete non-empty directory: $path\\n"; $code = 23; next }
				my ($size, $time) = (stat $in)[7, 9];
				next if $exists && $size == (stat $out)[7] && $time == (stat $out)[9];
				print ">f+++++++++ $path\\n" if $on{-i};
				next if $on{-n};
				cp($in, "$out.tmp") && utime($time, $time, "$out.tmp") && rename("$out.tmp", $out) or die;
			}
			if ($on{'--delete'} && $code != 23) {
				# se vuelve a leer: rsync compara cada carpeta cuando llega a ella
				my ($now, $deleted) = (tree($from), 0);
				for my $path (reverse sort keys %{tree($to)}) {
					next if $now->{$path};
					if (defined $max && $deleted >= $max) { $code = 25; last }
					$deleted++;
					(my $shown = $path) =~ s/\\n/\\\\#012/g;
					print "*deleting   $shown\\n" if $on{-i};
					next if $on{-n};
					-d "$to$path" && !-l "$to$path" ? rmdir "$to$path" : unlink "$to$path" or die;
				}
			}
			exit($code || ($vanished ? 24 : 0));
			""";

	public record Result(int exit, String output) {
	}

	public final Path home;
	// con espacios: una ruta sin comillas en el script se rompería
	public final Path source;
	public final Path target;
	private final Path bin;
	private final Path notes;
	private final Map<String, String> environment = new TreeMap<>();
	private final Map<Process, Path> outputs = new HashMap<>();

	public RsyncHost(Path root, String id, int port, String token, String certPem) throws IOException {
		home = Files.createDirectory(root.resolve("vigia-home"));
		source = Files.createDirectory(root.resolve("mis datos"));
		target = Files.createDirectory(root.resolve("mi copia"));
		bin = Files.createDirectory(root.resolve("bin"));
		notes = Files.writeString(root.resolve("apuntes"), "");
		Files.writeString(home.resolve("url"), "https://127.0.0.1:" + port + "\n");
		Files.writeString(home.resolve("api.crt"), certPem);
		Files.writeString(home.resolve(id + ".header"), "Authorization: Bearer " + token + "\n");
		rsync(RSYNC);
		environment.put("PATH", bin + ":/usr/bin:/bin");
		environment.put("HOME", home.toString());
		environment.put("VIGIA_HOME", home.toString());
		environment.put("VIGIA_RETRY_FOR", "3");
		environment.put("VIGIA_RETRY_EVERY", "1");
		environment.put("APUNTES", notes.toString());
		environment.put("ORIGEN", source.toString());
		environment.put("DESTINO", target.toString());
	}

	private void rsync(String script) throws IOException {
		Files.setPosixFilePermissions(Files.writeString(bin.resolve("rsync"), script),
				PosixFilePermissions.fromString("rwxr-xr-x"));
	}

	/** El disco no acepta la copia: se nota al forzar la escritura. */
	public void failingDisk() throws IOException {
		Files.setPosixFilePermissions(Files.writeString(bin.resolve("sync"), "#!/bin/bash\nexit 1\n"),
				PosixFilePermissions.fromString("rwxr-xr-x"));
	}

	/** Como si no estuviera instalado, aunque el equipo lo tenga. */
	public void removeRsync() throws IOException {
		rsync("#!/bin/bash\nexit 127\n");
	}

	/** El código de cada llamada a rsync, por orden; 0 deja el que le salga. */
	public RsyncHost codes(String codes) {
		environment.put("CODIGOS", codes);
		return this;
	}

	/** Una orden que se ejecuta con esa llamada ya leída la lista de archivos. */
	public RsyncHost during(int call, String command) {
		environment.put("A_MITAD", call + ":" + command);
		return this;
	}

	public RsyncHost waitIn(int call) {
		environment.put("ESPERA", Integer.toString(call));
		return this;
	}

	public Process start(String... arguments) throws IOException {
		List<String> command = Stream
				.concat(Stream.of("/bin/bash", Path.of("deploy", "vigia-rsync.sh").toAbsolutePath().toString()),
						Stream.of(arguments))
				.toList();
		Path output = home.resolve("salida-" + outputs.size());
		ProcessBuilder builder = new ProcessBuilder(command).redirectErrorStream(true).redirectOutput(output.toFile());
		builder.environment().clear();
		builder.environment().putAll(environment);
		Process process = builder.start();
		outputs.put(process, output);
		return process;
	}

	public Result run(String... arguments) throws IOException {
		return finish(start(arguments));
	}

	public Result finish(Process process) {
		try {
			if (!process.waitFor(60, TimeUnit.SECONDS)) {
				throw new IllegalStateException("el script no termina");
			}
			return new Result(process.exitValue(), Files.readString(outputs.get(process)));
		} catch (IOException e) {
			throw new UncheckedIOException(e);
		} catch (InterruptedException e) {
			throw new IllegalStateException(e);
		} finally {
			process.destroyForcibly();
		}
	}

	/** El pid del rsync que espera, o null si aún no ha llegado. */
	public Long waitingRsync() {
		try {
			String pid = Files.readString(Path.of(notes + ".pid")).strip();
			return pid.isEmpty() ? null : Long.valueOf(pid);
		} catch (IOException e) {
			return null;
		}
	}

	public void letItFinish() throws IOException {
		Files.writeString(Path.of(notes + ".sigue"), "");
	}

	/** Las llamadas a rsync, con sus argumentos. */
	public List<String> calls() throws IOException {
		return Files.readAllLines(notes);
	}

	/** Todo lo que hay en una carpeta: ruta, permisos, fecha y contenido. */
	public static Map<String, String> snapshot(Path folder) throws IOException {
		Map<String, String> found = new TreeMap<>();
		try (Stream<Path> files = Files.walk(folder)) {
			for (Path file : files.toList()) {
				String content = Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)
						? HexFormat.of().formatHex(Files.readAllBytes(file))
						: "carpeta o enlace";
				found.put(folder.relativize(file).toString(),
						Files.getPosixFilePermissions(file, LinkOption.NOFOLLOW_LINKS) + " "
								+ Files.getLastModifiedTime(file, LinkOption.NOFOLLOW_LINKS) + " " + content);
			}
		}
		return found;
	}
}
