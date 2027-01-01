package dev.luisbretones.vigia.api;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

import dev.luisbretones.vigia.support.TestCertificate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

@ExtendWith(OutputCaptureExtension.class)
class ApiSettingsTest {

	private static final String SECRET = "clave-pegada-por-error";

	@TempDir
	Path tempDir;

	private final Map<String, String> properties = new HashMap<>();

	@BeforeEach
	void completa() throws IOException {
		TestCertificate certificate = TestCertificate.shared();
		properties.put("vigia.api.address", "127.0.0.1");
		properties.put("vigia.api.cert", certificate.writeCert(tempDir).toString());
		properties.put("vigia.api.key", certificate.writeKey(tempDir).toString());
	}

	private ApiSettings settings() {
		return ApiSettings.from(properties::get).orElseThrow();
	}

	private String error() {
		Throwable error = catchThrowable(() -> ApiSettings.from(properties::get));
		assertThat(error).isInstanceOf(IllegalStateException.class).hasNoCause();
		assertThat(error.getMessage()).hasSizeLessThan(200).doesNotContain(SECRET, "BEGIN");
		return error.getMessage();
	}

	private void write(String property, String content) throws IOException {
		properties.put(property, Files.writeString(tempDir.resolve("otro"), content).toString());
	}

	@Test
	void sinNadaConfiguradoNoHayApi() {
		assertThat(ApiSettings.from(name -> null)).isEmpty();
		assertThat(ApiSettings.from(name -> "  ")).isEmpty();
	}

	@ParameterizedTest
	@ValueSource(strings = {"vigia.api.address", "vigia.api.cert", "vigia.api.key"})
	void aMediasDiceLoQueFalta(String missing) {
		properties.remove(missing);
		assertThat(error()).contains(missing);

		properties.put(missing, " ");
		assertThat(error()).contains(missing);
	}

	@Test
	void soloElPuertoTambienEsAMedias() {
		properties.clear();
		properties.put("vigia.api.port", "8443");

		assertThat(error()).contains("vigia.api.address", "vigia.api.cert", "vigia.api.key");
	}

	@Test
	void elPuertoEs8443SiNoSeIndica() {
		assertThat(settings().port()).isEqualTo(8443);

		properties.put("vigia.api.port", "65535");
		assertThat(settings().port()).isEqualTo(65535);
	}

	@ParameterizedTest
	@ValueSource(strings = {"0", "65536", "99999999999", "-1", "+1", "abc", " 8443", "8443 ", "08443", "٨٤٤٣", "1e3"})
	void unPuertoQueNoValeEsError(String port) {
		properties.put("vigia.api.port", port);

		assertThat(error()).contains("vigia.api.port");
	}

	@ParameterizedTest
	@ValueSource(strings = {"127.0.0.1", "10.0.0.1", "172.16.0.1", "172.31.255.254", "192.168.1.1"})
	void admiteDireccionesPrivadasYDeLoopback(String address) {
		properties.put("vigia.api.address", address);

		assertThat(settings().address().getHostAddress()).isEqualTo(address);
	}

	@ParameterizedTest
	@ValueSource(strings = {"0.0.0.0", "8.8.8.8", "172.15.0.1", "172.32.0.1", "192.169.0.1", "169.254.1.1", "224.0.0.1",
			"255.255.255.255", "localhost", "vigia.lan", "::1", "::", "[::1]", "fe80::1", "::ffff:192.168.1.1",
			"192.168.1", "192.168.1.256", "192.168.1.1.1", "192.168.01.1", "010.0.0.1", "192.168.1.1\n", " 192.168.1.1",
			"192.168.1.1/24", "192.168.1.1:80", "3232235777", "0xc0.0xa8.1.1", "*", "١٢٧.0.0.1"})
	void otraDireccionEsError(String address) {
		properties.put("vigia.api.address", address);

		assertThat(error()).contains("vigia.api.address");
	}

	@ParameterizedTest
	@ValueSource(strings = {"vigia.api.cert", "vigia.api.key"})
	void unArchivoQueNoValeEsErrorYNoSeCopia(String property) throws IOException {
		properties.put(property, tempDir.resolve("no-existe").toString());
		assertThat(error()).contains(property);

		properties.put(property, tempDir.toString());
		assertThat(error()).contains(property);

		for (String content : new String[]{"", SECRET, "-----BEGIN " + SECRET + "-----\nAAAA\n-----END X-----\n",
				"-----BEGIN PRIVATE KEY-----\n" + SECRET + "\n-----END PRIVATE KEY-----\n",
				"-----BEGIN CERTIFICATE-----\n" + SECRET + "\n-----END CERTIFICATE-----\n"}) {
			write(property, content);
			assertThat(error()).as(content).contains(property);
		}
	}

	@Test
	void laClavePegadaEnVezDeSuRutaNoSeCopia() {
		properties.put("vigia.api.key", "-----BEGIN PRIVATE KEY-----\n" + SECRET + "\n-----END PRIVATE KEY-----\n");

		assertThat(error()).contains("vigia.api.key");
	}

	@Test
	void elCertificadoYLaClaveCambiadosDeSitioEsError() {
		String cert = properties.get("vigia.api.cert");
		properties.put("vigia.api.cert", properties.get("vigia.api.key"));
		properties.put("vigia.api.key", cert);

		assertThat(error()).contains("vigia.api.cert");
	}

	// sin esta comprobación arrancaría y ningún trabajo podría conectar
	@ParameterizedTest
	@ValueSource(strings = {"EC", "RSA"})
	void laClaveDeOtroCertificadoEsError(String algorithm) throws IOException {
		write("vigia.api.key", TestCertificate.generate(algorithm).keyPem());

		assertThat(error()).contains("vigia.api.key", "certificado");
	}

	@ParameterizedTest
	@ValueSource(strings = {"RSA", "Ed25519"})
	void admiteOtrosTiposDeClave(String algorithm) throws IOException {
		TestCertificate certificate = TestCertificate.generate(algorithm);
		certificate.writeCert(tempDir);
		certificate.writeKey(tempDir);

		assertThat(settings().tls()).isNotNull();
	}

	@Test
	void unCertificadoCaducadoArrancaYLoDiceEnElLog(CapturedOutput output) throws IOException {
		TestCertificate expired = TestCertificate.generate("EC", "-startdate", "-10d", "-validity", "5");
		expired.writeCert(tempDir);
		expired.writeKey(tempDir);

		assertThat(settings().tls()).isNotNull();
		assertThat(output.getAll()).contains("WARN").contains("caducado");
	}
}
