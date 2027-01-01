package dev.luisbretones.vigia.api;

import java.util.regex.Pattern;

/** SHA-256 del token de un trabajo, en hexadecimal. */
public record TokenHash(String hex) {

	private static final Pattern FORMAT = Pattern.compile("[0-9a-f]{64}");

	public TokenHash {
		// lo recibido no va en el mensaje: acabaría en el log
		if (hex == null || !FORMAT.matcher(hex).matches()) {
			throw new IllegalArgumentException("El hash debe tener 64 cifras hexadecimales en minúscula");
		}
	}

	@Override
	public String toString() {
		return "TokenHash[oculto]";
	}
}
