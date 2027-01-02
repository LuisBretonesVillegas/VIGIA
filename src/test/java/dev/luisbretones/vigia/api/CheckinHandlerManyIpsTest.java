package dev.luisbretones.vigia.api;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.time.Clock;
import java.util.Map;

import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;
import org.junit.jupiter.api.Test;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** La memoria que gastan los límites por IP tiene un tope. */
class CheckinHandlerManyIpsTest {

	private final CheckinHandler handler = new CheckinHandler(Map.of(), null, Clock.systemUTC(), () -> 0);

	private HttpExchange requestFrom(int ip) throws Exception {
		HttpExchange exchange = mock(HttpExchange.class);
		InetAddress address = InetAddress.getByAddress(new byte[]{10, 0, (byte) (ip >> 8), (byte) ip});
		when(exchange.getRemoteAddress()).thenReturn(new InetSocketAddress(address, 1));
		when(exchange.getRequestURI()).thenReturn(URI.create("/otra"));
		when(exchange.getResponseHeaders()).thenReturn(new Headers());
		handler.handle(exchange);
		return exchange;
	}

	@Test
	void conMilVeinticuatroIpsApuntadasUnaNuevaRecibe429YLasDemasSiguen() throws Exception {
		for (int ip = 0; ip < 1023; ip++) {
			requestFrom(ip);
		}

		verify(requestFrom(1023)).sendResponseHeaders(404, -1);
		verify(requestFrom(1024)).sendResponseHeaders(429, -1);
		verify(requestFrom(0)).sendResponseHeaders(404, -1);
	}
}
