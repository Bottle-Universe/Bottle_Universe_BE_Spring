package app.bottleuniverse.common.cursor;

import app.bottleuniverse.common.error.ApiException;
import app.bottleuniverse.common.error.ErrorCode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class CursorCodecTest {

    private final CursorCodec codec = new CursorCodec(new ObjectMapper());

    @Test
    void dogamCursorRoundTripAndPythonParity() {
        String encoded = codec.encodeDogam("글렌피딕 12년", "whisky_wd_0001");
        assertThat(encoded).doesNotContain("=");

        CursorCodec.DogamCursor decoded = codec.decodeDogam(encoded);
        assertThat(decoded.name()).isEqualTo("글렌피딕 12년");
        assertThat(decoded.productId()).isEqualTo("whisky_wd_0001");

        // Python json.dumps(["Ardbeg 10", "whisky_01"], ensure_ascii=False)
        String pythonRaw = "[\"Ardbeg 10\", \"whisky_01\"]";
        String pythonCursor = Base64.getUrlEncoder().withoutPadding()
                .encodeToString(pythonRaw.getBytes(StandardCharsets.UTF_8));
        CursorCodec.DogamCursor fromPython = codec.decodeDogam(pythonCursor);
        assertThat(fromPython.name()).isEqualTo("Ardbeg 10");
        assertThat(fromPython.productId()).isEqualTo("whisky_01");
    }

    @Test
    void dogamCursorRejectsMalformedPayload() {
        String wrongShape = Base64.getUrlEncoder().withoutPadding()
                .encodeToString("[\"only-one\"]".getBytes(StandardCharsets.UTF_8));
        assertThatThrownBy(() -> codec.decodeDogam(wrongShape))
                .isInstanceOf(ApiException.class)
                .extracting(ex -> ((ApiException) ex).errorCode())
                .isEqualTo(ErrorCode.INVALID_CURSOR);

        assertThatThrownBy(() -> codec.decodeDogam("!!!not-base64!!!"))
                .isInstanceOf(ApiException.class)
                .extracting(ex -> ((ApiException) ex).errorCode())
                .isEqualTo(ErrorCode.INVALID_CURSOR);
    }

    @Test
    void dogamNameCursorRoundTripRejectsOtherLanguagesAndMalformedPayload() {
        CursorCodec.DogamNameCursor cursor = new CursorCodec.DogamNameCursor(1, "닷사이", "sake_0474");
        String encoded = codec.encodeDogamName("ko", cursor);
        assertThat(codec.decodeDogamName(encoded, "ko", 1)).isEqualTo(cursor);

        for (String wrong : new String[]{
                encoded,
                codec.encodeDogam("닷사이", "sake_0474"),
                codec.encodeDogamName("en", new CursorCodec.DogamNameCursor(1, "Dassai", "sake_0474")),
                "bnVsbA",
                "!!!not-base64!!!"
        }) {
            assertThatThrownBy(() -> codec.decodeDogamName(wrong, "en", 0))
                    .isInstanceOf(ApiException.class)
                    .extracting(ex -> ((ApiException) ex).errorCode())
                    .isEqualTo(ErrorCode.INVALID_CURSOR);
        }
    }

    @Test
    void timestampUuidCursorRoundTripAndNaiveTimestampRejection() {
        OffsetDateTime ts = OffsetDateTime.of(2026, 11, 22, 3, 0, 0, 0, ZoneOffset.UTC);
        UUID id = UUID.fromString("123e4567-e89b-12d3-a456-426614174000");

        String encoded = codec.encodeTimestampUuid(ts, id);
        CursorCodec.TimestampUuidCursor decoded = codec.decodeTimestampUuid(encoded);
        assertThat(decoded.timestamp()).isEqualTo(ts);
        assertThat(decoded.id()).isEqualTo(id);

        // Python isoformat() uses +00:00
        String pythonCursor = Base64.getUrlEncoder().withoutPadding()
                .encodeToString(("2026-11-22T03:00:00+00:00|" + id).getBytes(StandardCharsets.UTF_8));
        CursorCodec.TimestampUuidCursor fromPython = codec.decodeTimestampUuid(pythonCursor);
        assertThat(fromPython.timestamp().toInstant()).isEqualTo(ts.toInstant());
        assertThat(fromPython.id()).isEqualTo(id);

        // Naive timestamp without timezone offset must fail
        String naiveCursor = Base64.getUrlEncoder().withoutPadding()
                .encodeToString(("2026-11-22T03:00:00|" + id).getBytes(StandardCharsets.UTF_8));
        assertThatThrownBy(() -> codec.decodeTimestampUuid(naiveCursor))
                .isInstanceOf(ApiException.class)
                .extracting(ex -> ((ApiException) ex).errorCode())
                .isEqualTo(ErrorCode.INVALID_CURSOR);
    }

    @Test
    void timestampKeyCursorRoundTripAndEmptyKeyRejection() {
        OffsetDateTime ts = OffsetDateTime.of(2026, 11, 23, 12, 30, 0, 0, ZoneOffset.UTC);
        String encoded = codec.encodeTimestampKey(ts, "whisky_wd_0695");
        CursorCodec.TimestampKeyCursor decoded = codec.decodeTimestampKey(encoded);
        assertThat(decoded.timestamp()).isEqualTo(ts);
        assertThat(decoded.key()).isEqualTo("whisky_wd_0695");

        String missingKey = Base64.getUrlEncoder().withoutPadding()
                .encodeToString("2026-11-23T12:30:00+00:00|".getBytes(StandardCharsets.UTF_8));
        assertThatThrownBy(() -> codec.decodeTimestampKey(missingKey))
                .isInstanceOf(ApiException.class)
                .extracting(ex -> ((ApiException) ex).errorCode())
                .isEqualTo(ErrorCode.INVALID_CURSOR);
    }
}
