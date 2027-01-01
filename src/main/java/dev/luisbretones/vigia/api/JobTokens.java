package dev.luisbretones.vigia.api;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/** Comprueba que un token es el de ese trabajo. */
final class JobTokens {

	private static final Pattern HEADER = Pattern.compile("Bearer [0-9a-f]{64}");
	private static final int TOKEN_START = "Bearer ".length();

	private final Map<String, byte[]> hashes = new HashMap<>();
	// al azar: nadie puede conocer un token que dé este hash
	private final byte[] unknownJob = new byte[32];

	JobTokens(Map<String, TokenHash> tokens) {
		tokens.forEach((jobId, hash) -> hashes.put(jobId, HexFormat.of().parseHex(hash.hex())));
		new SecureRandom().nextBytes(unknownJob);
	}

	/**
	 * Falso tanto si el trabajo no existe como si el token falta o no es el suyo, y
	 * con el mismo trabajo hecho en todos los casos.
	 */
	boolean accepts(String jobId, List<String> authorization) {
		String header = authorization != null && authorization.size() == 1 ? authorization.getFirst() : "";
		boolean wellFormed = HEADER.matcher(header).matches();
		byte[] received = sha256(wellFormed ? header.substring(TOKEN_START) : "0".repeat(64));
		boolean same = MessageDigest.isEqual(hashes.getOrDefault(jobId, unknownJob), received);
		return same && wellFormed;
	}

	private static byte[] sha256(String token) {
		try {
			return MessageDigest.getInstance("SHA-256").digest(token.getBytes(StandardCharsets.US_ASCII));
		} catch (NoSuchAlgorithmException e) {
			throw new IllegalStateException("Java sin SHA-256");
		}
	}
}
