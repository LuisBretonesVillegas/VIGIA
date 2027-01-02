package dev.luisbretones.vigia.support;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

/**
 * El equipo de las copias: ejecuta los scripts de deploy/ con bash, curl y gzip
 * de verdad. pg_dump, pg_restore y mariadb-dump son dobles, porque aquí no
 * están instalados. El doble de curl solo apunta sus argumentos y llama al de
 * verdad.
 */
public final class DumpHost {

	public static final String DATABASE_PASSWORD = "clave-de-la-base";
	private static final String MODE = "MODO";

	private static final String PG_DUMP = """
			#!/bin/bash
			printf 'pg_dump %s\\n' "$*" >> "$APUNTES"
			for a; do case $a in --file=*) salida=${a#--file=};; esac; done
			case $MODO in
			vacio) : > "$salida";;
			grande) { printf PGDMP; head -c 2000 /dev/urandom; printf FIN; } > "$salida";;
			cortado) printf 'PGDMP datos a med' > "$salida";;
			falla) printf 'PGDMP datos FIN' > "$salida"; exit 1;;
			lleno) { printf PGDMP; head -c 200000 /dev/urandom; printf FIN; } > "$salida" || exit 1;;
			espera) printf PGDMP > "$salida"; echo $$ > "$APUNTES.pid"
				while [ ! -e "$APUNTES.sigue" ]; do ((SECONDS < 60)) || exit 1; sleep 0.1; done; printf ' datos FIN' >> "$salida";;
			*) printf 'PGDMP datos FIN' > "$salida";;
			esac
			""";
	private static final String PG_RESTORE = """
			#!/bin/bash
			printf 'pg_restore %s\\n' "$*" >> "$APUNTES"
			archivo=${!#}
			[ "$(head -c 5 "$archivo")" = PGDMP ] && [ "$(tail -c 3 "$archivo")" = FIN ]
			""";
	private static final String MARIADB_DUMP = """
			#!/bin/bash
			printf 'mariadb-dump %s\\n' "$*" >> "$APUNTES"
			case $MODO in
			vacio) exit 0;;
			grande) head -c 2000 /dev/urandom | base64;;
			cortado) printf 'CREATE TABLE a (b int);\\nINSERT INTO a VAL'; exit 0;;
			falla) printf 'CREATE TABLE a (b int);\\n-- Dump completed on 2027-01-02\\n'; exit 2;;
			lleno) head -c 200000 /dev/urandom | base64;;
			espera) echo $$ > "$APUNTES.pid"; while [ ! -e "$APUNTES.sigue" ]; do ((SECONDS < 60)) || exit 1; sleep 0.1; done;;
			opcion) echo "mariadb-dump: unknown variable 'pasword=clave-de-la-base'" >&2; exit 7;;
			sufijo) echo "mariadb-dump: Unknown suffix 'c' used for variable 'port' (value 'clave-de-la-base')" >&2; exit 7;;
			esac
			printf 'CREATE TABLE a (b int);\\n-- Dump completed on 2027-01-02  2:00:01\\n'
			""";
	private static final String CURL = """
			#!/bin/bash
			printf 'curl %s\\n' "$*" >> "$APUNTES"
			exec /usr/bin/curl "$@"
			""";

	public record Result(int exit, String output) {
	}

	public final Path home;
	public final Path dumps;
	private final Path bin;
	private final Path notes;
	private final Map<String, String> environment = new TreeMap<>();
	private final Map<Process, Path> outputs = new HashMap<>();

	public DumpHost(Path root, String id, int port, String token, String certPem) throws IOException {
		home = Files.createDirectory(root.resolve("vigia-home"));
		// con espacio: una ruta sin comillas en el script se rompería
		dumps = Files.createDirectory(root.resolve("mis copias"));
		bin = Files.createDirectory(root.resolve("bin"));
		notes = root.resolve("apuntes");
		Files.writeString(home.resolve("url"), "https://127.0.0.1:" + port + "\n");
		Files.writeString(home.resolve("api.crt"), certPem);
		Files.writeString(home.resolve(id + ".header"), "Authorization: Bearer " + token + "\n");
		Files.writeString(home.resolve(id + ".pg"), "[vigia]\nuser=copias\npassword=" + DATABASE_PASSWORD + "\n");
		Files.writeString(home.resolve(id + ".cnf"), "[client]\nuser=copias\npassword=" + DATABASE_PASSWORD + "\n");
		Files.writeString(notes, "");
		tool("pg_dump", PG_DUMP);
		tool("pg_restore", PG_RESTORE);
		tool("mariadb-dump", MARIADB_DUMP);
		tool("curl", CURL);
		environment.put("PATH", bin + ":/usr/bin:/bin");
		environment.put("HOME", home.toString());
		environment.put("VIGIA_HOME", home.toString());
		environment.put("VIGIA_RETRY_FOR", "3");
		environment.put("VIGIA_RETRY_EVERY", "1");
		environment.put("APUNTES", notes.toString());
		environment.put(MODE, "bueno");
	}

	private void tool(String name, String script) throws IOException {
		Path file = Files.writeString(bin.resolve(name), script);
		Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rwxr-xr-x"));
	}

	public void removeTool(String name) throws IOException {
		Files.delete(bin.resolve(name));
	}

	public DumpHost mode(String mode) {
		environment.put(MODE, mode);
		return this;
	}

	/** Un mv que falla, como si no se pudiera dar el nombre definitivo. */
	public void failingMove() throws IOException {
		tool("mv", "#!/bin/bash\nexit 1\n");
	}

	/** Una variable más en el entorno del script. */
	public void variable(String name, String value) {
		environment.put(name, value);
	}

	/** "postgres" o "mariadb", con sus argumentos normales. */
	public Process startDump(String kind, String id) throws IOException {
		return kind.equals("postgres")
				? start(kind, id, dumps.toString(), "10")
				: start(kind, id, dumps.toString(), "10", "tienda");
	}

	public Process start(String kind, String... arguments) throws IOException {
		// el límite de tamaño hace fallar la escritura como un disco lleno
		String limit = environment.get(MODE).equals("lleno") ? "ulimit -f 64; " : "";
		List<String> command = Stream.concat(
				Stream.of("/bin/bash", "-c", limit + "exec \"$@\"", "bash",
						Path.of("deploy", "vigia-dump-" + kind + ".sh").toAbsolutePath().toString()),
				Stream.of(arguments)).toList();
		// a un archivo: un proceso huérfano dejaría abierta una tubería
		Path output = home.resolve("salida-" + outputs.size());
		ProcessBuilder builder = new ProcessBuilder(command).redirectErrorStream(true).redirectOutput(output.toFile());
		builder.environment().clear();
		builder.environment().putAll(environment);
		Process process = builder.start();
		outputs.put(process, output);
		return process;
	}

	public Result dump(String kind, String id) throws IOException {
		return finish(startDump(kind, id));
	}

	public Result finish(Process process) {
		try {
			if (!process.waitFor(30, TimeUnit.SECONDS)) {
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

	/** El pid del volcado que espera, o null si aún no ha empezado. */
	public Long waitingDump() {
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

	/** Los argumentos de cada programa: lo que enseñaría ps. */
	public String commandLines() throws IOException {
		return Files.readString(notes);
	}

	/** Todo lo que hay en la carpeta, ocultos incluidos. */
	public List<Path> files() {
		try (Stream<Path> files = Files.list(dumps)) {
			return files.sorted().toList();
		} catch (IOException e) {
			throw new UncheckedIOException(e);
		}
	}
}
