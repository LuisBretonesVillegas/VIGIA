package dev.luisbretones.vigia.api;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;

class CheckinBodyTest {

	private static final String RUN = "run_id=11111111-2222-3333-4444-55555555abcd";
	private static final CheckinBody EXPECTED = new CheckinBody(UUID.fromString("11111111-2222-3333-4444-55555555abcd"),
			Instant.ofEpochSecond(1_800_000_000));

	private static CheckinBody parse(String text) {
		return CheckinBody.parse(text.getBytes(StandardCharsets.UTF_8));
	}

	@Test
	void admiteLosDosCamposEnCualquierOrden() {
		assertThat(parse(RUN + "&finished_at=1800000000")).isEqualTo(EXPECTED);
		assertThat(parse("finished_at=1800000000&" + RUN)).isEqualTo(EXPECTED);
		assertThat(parse("run_id=11111111-2222-3333-4444-55555555ABCD&finished_at=1800000000")).isEqualTo(EXPECTED);
	}

	@ParameterizedTest
	@ValueSource(strings = {"", "&", RUN, "finished_at=1800000000", RUN + "&finished_at=", RUN + "&finished_at=-1",
			RUN + "&finished_at=1.5", RUN + "&finished_at=1e9", RUN + "&finished_at=+1", RUN + "&finished_at= 1",
			RUN + "&finished_at=999999999999", RUN + "&finished_at=99999999999999999999", RUN + "&finished_at=١",
			RUN + "&finished_at=1800000000\n", RUN + "&finished_at=1800000000&", "&" + RUN + "&finished_at=1800000000",
			RUN + "&" + RUN + "&finished_at=1800000000", RUN + "&finished_at=1&finished_at=2",
			RUN + "&finished_at=1800000000&x=1", RUN + "&&finished_at=1800000000", RUN + ";finished_at=1800000000",
			"RUN_ID=11111111-2222-3333-4444-55555555abcd&finished_at=1800000000",
			"run_id=1-1-1-1-1&finished_at=1800000000", "run_id=&finished_at=1800000000",
			"run_id=11111111222233334444555555555555&finished_at=1800000000",
			"run_id=11111111-2222-3333-4444-55555555abcg&finished_at=1800000000",
			"run_id=%31%31111111-2222-3333-4444-55555555abcd&finished_at=1800000000",
			"{\"run_id\":\"11111111-2222-3333-4444-55555555abcd\",\"finished_at\":1800000000}",
			RUN + "&finished_at=1800000000\0", "\uFEFF" + RUN + "&finished_at=1800000000"})
	void cualquierOtraCosaNoVale(String body) {
		assertThat(parse(body)).isNull();
	}
}
