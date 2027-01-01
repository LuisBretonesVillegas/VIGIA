package dev.luisbretones.vigia.support;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.TimeUnit;

import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;

/**
 * Certificado propio para 127.0.0.1, generado en cada ejecución con el keytool
 * del JDK. Nunca hay una clave en el repositorio.
 */
public final class TestCertificate {

	private static final String PASSWORD = "solo-para-el-almacen-del-test";
	private static TestCertificate shared;

	private final String certPem;
	private final String keyPem;
	private final SSLContext trusting;

	private TestCertificate(KeyStore store) throws GeneralSecurityException, IOException {
		this.certPem = pem("CERTIFICATE", store.getCertificate("api").getEncoded());
		this.keyPem = pem("PRIVATE KEY", store.getKey("api", PASSWORD.toCharArray()).getEncoded());
		KeyStore trusted = KeyStore.getInstance(KeyStore.getDefaultType());
		trusted.load(null, null);
		trusted.setCertificateEntry("api", store.getCertificate("api"));
		TrustManagerFactory trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
		trust.init(trusted);
		this.trusting = SSLContext.getInstance("TLS");
		this.trusting.init(null, trust.getTrustManagers(), null);
	}

	/** El mismo para toda la JVM: generarlo tarda. */
	public static synchronized TestCertificate shared() {
		if (shared == null) {
			shared = generate("EC");
		}
		return shared;
	}

	public static TestCertificate generate(String algorithm, String... extra) {
		try {
			Path dir = Files.createTempDirectory("vigia-cert");
			Path file = dir.resolve("api.p12");
			List<String> command = new ArrayList<>(List.of(
					Path.of(System.getProperty("java.home"), "bin", "keytool").toString(), "-genkeypair", "-alias",
					"api", "-keyalg", algorithm, "-dname", "CN=vigia-test", "-ext", "san=ip:127.0.0.1", "-storetype",
					"PKCS12", "-keystore", file.toString(), "-storepass", PASSWORD));
			command.addAll(List.of(extra));
			try {
				Process keytool = new ProcessBuilder(command).redirectErrorStream(true)
						.redirectOutput(dir.resolve("out").toFile()).start();
				if (!keytool.waitFor(60, TimeUnit.SECONDS) || keytool.exitValue() != 0) {
					throw new IllegalStateException("keytool: " + Files.readString(dir.resolve("out")));
				}
				KeyStore store = KeyStore.getInstance("PKCS12");
				try (InputStream in = Files.newInputStream(file)) {
					store.load(in, PASSWORD.toCharArray());
				}
				return new TestCertificate(store);
			} finally {
				Files.deleteIfExists(file);
				Files.deleteIfExists(dir.resolve("out"));
				Files.deleteIfExists(dir);
			}
		} catch (IOException | GeneralSecurityException | InterruptedException e) {
			throw new IllegalStateException(e);
		}
	}

	private static String pem(String type, byte[] der) {
		return "-----BEGIN " + type + "-----\n" + Base64.getMimeEncoder(64, new byte[]{'\n'}).encodeToString(der)
				+ "\n-----END " + type + "-----\n";
	}

	public String certPem() {
		return certPem;
	}

	public String keyPem() {
		return keyPem;
	}

	public Path writeCert(Path dir) throws IOException {
		return Files.writeString(dir.resolve("api.crt"), certPem);
	}

	public Path writeKey(Path dir) throws IOException {
		return Files.writeString(dir.resolve("api.key"), keyPem);
	}

	/** Para el cliente: solo se fía de este certificado. */
	public SSLContext trusting() {
		return trusting;
	}
}
