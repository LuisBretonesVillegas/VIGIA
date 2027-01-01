package dev.luisbretones.vigia.api;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.PrivateKey;
import java.security.Signature;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.function.UnaryOperator;
import java.util.regex.Pattern;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ssl.pem.PemContent;
import org.springframework.boot.ssl.pem.PemSslStore;
import org.springframework.boot.ssl.pem.PemSslStoreBundle;

/**
 * Dónde escucha la API y con qué certificado. Ningún error copia lo recibido:
 * alguien puede pegar la clave donde va su ruta.
 */
public record ApiSettings(InetAddress address, int port, SSLContext tls) {

	private static final Logger log = LoggerFactory.getLogger(ApiSettings.class);
	private static final String ADDRESS = "vigia.api.address";
	private static final String PORT = "vigia.api.port";
	private static final String CERT = "vigia.api.cert";
	private static final String KEY = "vigia.api.key";
	private static final String DEFAULT_PORT = "8443";
	// sin ceros a la izquierda: 010 es 8 para unos programas y 10 para otros
	private static final String BYTE = "(0|[1-9][0-9]{0,2})";
	private static final Pattern IPV4 = Pattern.compile(BYTE + "(\\." + BYTE + "){3}");
	private static final Pattern PORT_NUMBER = Pattern.compile("[1-9][0-9]{0,4}");

	/** Vacío si no hay nada configurado. A medias es un error. */
	public static Optional<ApiSettings> from(UnaryOperator<String> property) {
		String port = value(property, PORT);
		List<String> missing = new ArrayList<>();
		for (String name : List.of(ADDRESS, CERT, KEY)) {
			if (value(property, name) == null) {
				missing.add(name);
			}
		}
		if (missing.size() == 3 && port == null) {
			return Optional.empty();
		}
		if (!missing.isEmpty()) {
			throw new IllegalStateException("la API está a medias: falta " + String.join(", ", missing));
		}
		return Optional.of(new ApiSettings(address(value(property, ADDRESS)), port(port == null ? DEFAULT_PORT : port),
				tls(value(property, CERT), value(property, KEY))));
	}

	private static String value(UnaryOperator<String> property, String name) {
		String value = property.apply(name);
		return value == null || value.isBlank() ? null : value;
	}

	private static InetAddress address(String text) {
		if (IPV4.matcher(text).matches()) {
			try {
				// con solo números no consulta ningún DNS
				InetAddress address = InetAddress.getByName(text);
				if (address.isSiteLocalAddress() || address.isLoopbackAddress()) {
					return address;
				}
			} catch (UnknownHostException e) {
				// un número mayor que 255: cae en el error de abajo
			}
		}
		throw new IllegalStateException(
				ADDRESS + " debe ser una IPv4 privada o de loopback escrita con números, nunca 0.0.0.0");
	}

	private static int port(String text) {
		if (!PORT_NUMBER.matcher(text).matches() || Integer.parseInt(text) > 65535) {
			throw new IllegalStateException(PORT + " debe ser un número entre 1 y 65535");
		}
		return Integer.parseInt(text);
	}

	private static SSLContext tls(String certPath, String keyPath) {
		List<X509Certificate> chain = read(CERT, certPath, PemContent::getCertificates);
		PrivateKey key = read(KEY, keyPath, PemContent::getPrivateKey);
		X509Certificate certificate = chain.getFirst();
		if (!match(certificate, key)) {
			throw new IllegalStateException(KEY + " no es la clave del certificado de " + CERT);
		}
		try {
			certificate.checkValidity();
		} catch (CertificateException e) {
			// no impide arrancar: dejaría de vigilar también los checks
			log.warn("el certificado de la API ha caducado o todavía no vale: los trabajos no podrán avisar");
		}
		try {
			KeyManagerFactory keys = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
			keys.init(new PemSslStoreBundle(PemSslStore.of(chain, key), null).getKeyStore(), null);
			SSLContext context = SSLContext.getInstance("TLS");
			context.init(keys.getKeyManagers(), null, null);
			return context;
		} catch (GeneralSecurityException | RuntimeException e) {
			throw new IllegalStateException(
					"el certificado de la API no se puede usar: " + e.getClass().getSimpleName());
		}
	}

	private interface PemPart<T> {
		T from(PemContent content);
	}

	private static <T> T read(String property, String path, PemPart<T> part) {
		T found = null;
		try {
			found = part.from(PemContent.load(Path.of(path)));
		} catch (Exception e) {
			// sin la causa: su mensaje puede llevar lo leído
			throw new IllegalStateException(
					property + ": no se puede leer el archivo PEM (" + e.getClass().getSimpleName() + ")");
		}
		if (found == null) {
			throw new IllegalStateException(property + ": el archivo PEM no contiene lo que hace falta");
		}
		return found;
	}

	/** Firma con la clave y comprueba la firma con el certificado. */
	private static boolean match(X509Certificate certificate, PrivateKey key) {
		try {
			String algorithm = switch (key.getAlgorithm()) {
				case "EC" -> "SHA256withECDSA";
				case "RSA" -> "SHA256withRSA";
				default -> key.getAlgorithm();
			};
			byte[] sample = {1, 2, 3};
			Signature signature = Signature.getInstance(algorithm);
			signature.initSign(key);
			signature.update(sample);
			byte[] signed = signature.sign();
			signature.initVerify(certificate.getPublicKey());
			signature.update(sample);
			return signature.verify(signed);
		} catch (GeneralSecurityException e) {
			return false;
		}
	}
}
