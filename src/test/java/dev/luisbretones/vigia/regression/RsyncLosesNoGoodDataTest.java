package dev.luisbretones.vigia.regression;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import dev.luisbretones.vigia.support.RsyncFixture;
import dev.luisbretones.vigia.support.RsyncHost;
import dev.luisbretones.vigia.support.RsyncHost.Result;

import static org.assertj.core.api.Assertions.assertThat;

/** Casos que encontró la fase adversarial de la 2.2. */
class RsyncLosesNoGoodDataTest extends RsyncFixture {

	/**
	 * En una cadena A, B y C, B lleva las dos marcas. La de destino contaba como
	 * dato: con B vacío, la copia salía buena y vaciaba C.
	 */
	@ParameterizedTest
	@ValueSource(strings = {TARGET_MARK, "sub/" + TARGET_MARK, "sub/" + SOURCE_MARK})
	void lasMarcasNoSonDatos(String mark) throws IOException {
		for (String name : new String[]{"a.txt", "b.txt", "c.txt", "años 90/d e.txt"}) {
			Files.delete(host.source.resolve(name));
		}
		write(host.source.resolve(mark), "otro-trabajo");

		failsWithoutTouchingTheTarget(host.run(ID, source, target, "1000"));
	}

	/**
	 * Con un montaje "bind", el origen puede estar dentro del destino sin que se
	 * vea en las rutas. Borrar una carpeta con marca es borrar el origen o la copia
	 * de otro trabajo.
	 */
	@ParameterizedTest
	@ValueSource(strings = {SOURCE_MARK, TARGET_MARK})
	void noBorraUnaCarpetaConLaMarcaDeUnTrabajo(String mark) throws IOException {
		write(host.target.resolve("años 90/otra copia/" + mark), "otro-trabajo");
		write(host.target.resolve("años 90/otra copia/dato"), "dato");
		before = RsyncHost.snapshot(host.target);

		failsWithoutTouchingTheTarget(host.run(ID, source, target, "1000"));
	}

	/** Al repetir el ensayo tras un 24 se sumaban los borrados de los dos. */
	@Test
	void repetirElEnsayoNoCuentaLosBorradosDosVeces() throws IOException {
		write(host.source.resolve("temporal"), "desaparece");

		Result result = host.during(1, "rm \"$ORIGEN/temporal\"").run(ID, source, target, "2");

		assertThat(result.exit()).as(result.output()).isZero();
		assertThat(finals()).containsExactly("SUCCESS");
		assertThat(host.target.resolve("viejo.txt")).doesNotExist();
	}

	/** Nadie probaba que un error al escribir en el disco impidiera el éxito. */
	@Test
	void siElDiscoNoAceptaLaCopiaEsUnFallo() throws IOException {
		host.failingDisk();

		failsWithoutTouchingTheTarget(host.run(ID, source, target));
	}

	/** Sin máximo, rsync también cambia un archivo por una carpeta. */
	@Test
	void unArchivoQueAhoraEsCarpetaSeCopia() throws IOException {
		Path file = host.source.resolve("a.txt");
		Files.delete(file);
		write(file.resolve("dentro"), "dato");

		assertThat(host.run(ID, source, target).exit()).isZero();

		assertThat(host.target.resolve("a.txt/dentro")).hasContent("dato");
	}

	/** Entre los dos intentos, el origen puede haber pasado a ser otro. */
	@Test
	void noRepiteSiElOrigenYaNoEsElSuyo() throws IOException {
		String change = "cd \"$ORIGEN\" && rm c.txt && echo otro > .vigia-origen && echo x > ajeno";

		failsWithoutTouchingTheTarget(host.during(1, change).run(ID, source, target));
	}
}
