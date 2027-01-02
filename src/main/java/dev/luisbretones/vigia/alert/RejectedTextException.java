package dev.luisbretones.vigia.alert;

/** El mensaje se recibió y no vale: repetirlo igual no lo arregla. */
public final class RejectedTextException extends AlertException {

	public RejectedTextException(String message) {
		super(message);
	}
}
