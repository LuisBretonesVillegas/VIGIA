package dev.luisbretones.vigia.config;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.DuplicateKeyException;
import org.yaml.snakeyaml.constructor.SafeConstructor;
import org.yaml.snakeyaml.error.MarkedYAMLException;
import org.yaml.snakeyaml.nodes.MappingNode;
import org.yaml.snakeyaml.nodes.Node;
import org.yaml.snakeyaml.nodes.NodeTuple;
import org.yaml.snakeyaml.nodes.ScalarNode;
import org.yaml.snakeyaml.nodes.SequenceNode;
import org.yaml.snakeyaml.nodes.Tag;
import org.yaml.snakeyaml.parser.ParserException;
import org.yaml.snakeyaml.reader.ReaderException;
import org.yaml.snakeyaml.reader.UnicodeReader;
import org.yaml.snakeyaml.scanner.ScannerException;

/** Lee el YAML sin admitir nada que pueda tapar unos trabajos en silencio. */
final class StrictYaml {

	private StrictYaml() {
	}

	static Object read(Path file) throws IOException {
		byte[] content = Files.readAllBytes(file);
		LoaderOptions options = new LoaderOptions();
		// con la clave repetida ganaría la última y lo anterior se perdería sin avisar
		options.setAllowDuplicateKeys(false);
		Yaml yaml = new Yaml(new SafeConstructor(options));
		try {
			rejectHiddenKeys(file, yaml.compose(new UnicodeReader(new ByteArrayInputStream(content))));
			return yaml.load(new ByteArrayInputStream(content));
		} catch (ConfigException e) {
			throw e;
		} catch (RuntimeException | StackOverflowError e) {
			// con una etiqueta que no encaja, SnakeYAML lanza excepciones de todo tipo, y
			// con una clave que se contiene a sí misma agota la pila
			throw new ConfigException("YAML inválido en " + file + ": " + problem(e));
		}
	}

	/**
	 * SnakeYAML no ve las claves repetidas que llegan por "<<" o por un !!omap. En
	 * un check se admiten, como siempre.
	 */
	private static void rejectHiddenKeys(Path file, Node root) {
		if (!(root instanceof MappingNode rootMap)) {
			throw new ConfigException("el YAML debe tener una clave raíz 'checks': " + file);
		}
		rejectMerge(rootMap, "la raíz");
		for (NodeTuple tuple : rootMap.getValue()) {
			if (tuple.getKeyNode() instanceof ScalarNode key && key.getValue().equals("jobs")
					&& tuple.getValueNode() instanceof SequenceNode jobs) {
				int position = 0;
				for (Node job : jobs.getValue()) {
					position++;
					if (!(job instanceof MappingNode map)) {
						throw new ConfigException(
								"trabajo " + position + ": debe ser un mapa con id, schedule, grace y token_sha256");
					}
					rejectMerge(map, "trabajo " + position);
				}
			}
		}
	}

	private static void rejectMerge(MappingNode map, String where) {
		if (map.getValue().stream().anyMatch(tuple -> tuple.getKeyNode().getTag().equals(Tag.MERGE))) {
			throw new ConfigException(where + ": no se admite '<<', escribe las claves enteras");
		}
	}

	// sin el fragmento del archivo ni el valor: puede ser un id no válido
	private static String problem(Throwable e) {
		String line = e instanceof MarkedYAMLException marked && marked.getProblemMark() != null
				? "línea " + (marked.getProblemMark().getLine() + 1) + ": "
				: "";
		return line + switch (e) {
			case ScannerException syntax -> syntax.getProblem();
			case ParserException tag when tag.getProblem().contains("tag handle") -> "etiqueta sin definir";
			case ParserException syntax -> syntax.getProblem();
			case DuplicateKeyException duplicate -> duplicate.getProblem();
			case MarkedYAMLException reference -> "alias o etiqueta no válidos";
			case ReaderException reader -> "contiene caracteres no admitidos";
			default -> "un valor no encaja con su etiqueta, o el archivo es demasiado grande o no es UTF-8";
		};
	}
}
