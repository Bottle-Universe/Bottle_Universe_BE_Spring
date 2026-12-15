package app.bottleuniverse.common.cursor;

import app.bottleuniverse.common.error.ApiException;
import app.bottleuniverse.common.error.ErrorCode;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import org.springframework.stereotype.Component;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.time.OffsetDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.Base64;
import java.util.UUID;

/**
 * 기존 FastAPI 백엔드의 3종 커서 인코딩·디코딩 계약을 100% 호환하는 코덱.
 *
 * <ol>
 *   <li>도감 목록: Base64URL(무패딩) JSON 2원소 배열 {@code [name, product_id]}</li>
 *   <li>리뷰·스캔 이력: Base64URL(무패딩) {@code <ISO-8601-with-tz>|<uuid>}</li>
 *   <li>개인 보관함: Base64URL(무패딩) {@code <ISO-8601-with-tz>|<product_id>}</li>
 * </ol>
 */
@Component
public class CursorCodec {

    private static final Base64.Encoder URL_ENCODER = Base64.getUrlEncoder().withoutPadding();
    private static final Base64.Decoder URL_DECODER = Base64.getUrlDecoder();

    private final ObjectMapper objectMapper;

    public CursorCodec(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    public record DogamCursor(String name, String productId) {
    }

    public record TimestampUuidCursor(OffsetDateTime timestamp, UUID id) {
    }

    public record TimestampKeyCursor(OffsetDateTime timestamp, String key) {
    }

    public String encodeDogam(String name, String productId) {
        ArrayNode array = objectMapper.createArrayNode();
        array.add(name);
        array.add(productId);
        return URL_ENCODER.encodeToString(array.toString().getBytes(StandardCharsets.UTF_8));
    }

    public DogamCursor decodeDogam(String cursor) {
        String decoded = decodeBase64UrlStrict(cursor);
        try {
            JsonNode node = objectMapper.readTree(decoded);
            if (!node.isArray() || node.size() != 2 || !node.get(0).isTextual() || !node.get(1).isTextual()) {
                throw new ApiException(ErrorCode.INVALID_CURSOR);
            }
            return new DogamCursor(node.get(0).asText(), node.get(1).asText());
        } catch (ApiException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new ApiException(ErrorCode.INVALID_CURSOR);
        }
    }

    public String encodeTimestampUuid(OffsetDateTime timestamp, UUID id) {
        String raw = DateTimeFormatter.ISO_OFFSET_DATE_TIME.format(timestamp) + "|" + id;
        return URL_ENCODER.encodeToString(raw.getBytes(StandardCharsets.UTF_8));
    }

    public TimestampUuidCursor decodeTimestampUuid(String cursor) {
        String decoded = decodeBase64UrlStrict(cursor);
        int sep = decoded.indexOf('|');
        if (sep <= 0 || sep == decoded.length() - 1) {
            throw new ApiException(ErrorCode.INVALID_CURSOR);
        }
        String tsPart = decoded.substring(0, sep);
        String uuidPart = decoded.substring(sep + 1);
        try {
            OffsetDateTime timestamp = OffsetDateTime.parse(tsPart);
            UUID id = UUID.fromString(uuidPart);
            return new TimestampUuidCursor(timestamp, id);
        } catch (DateTimeParseException | IllegalArgumentException ex) {
            throw new ApiException(ErrorCode.INVALID_CURSOR);
        }
    }

    public String encodeTimestampKey(OffsetDateTime timestamp, String key) {
        if (key == null || key.isEmpty()) {
            throw new IllegalArgumentException("Cursor key must not be empty");
        }
        String raw = DateTimeFormatter.ISO_OFFSET_DATE_TIME.format(timestamp) + "|" + key;
        return URL_ENCODER.encodeToString(raw.getBytes(StandardCharsets.UTF_8));
    }

    public TimestampKeyCursor decodeTimestampKey(String cursor) {
        String decoded = decodeBase64UrlStrict(cursor);
        int sep = decoded.indexOf('|');
        if (sep <= 0 || sep == decoded.length() - 1) {
            throw new ApiException(ErrorCode.INVALID_CURSOR);
        }
        String tsPart = decoded.substring(0, sep);
        String keyPart = decoded.substring(sep + 1);
        if (keyPart.isEmpty()) {
            throw new ApiException(ErrorCode.INVALID_CURSOR);
        }
        try {
            OffsetDateTime timestamp = OffsetDateTime.parse(tsPart);
            return new TimestampKeyCursor(timestamp, keyPart);
        } catch (DateTimeParseException ex) {
            throw new ApiException(ErrorCode.INVALID_CURSOR);
        }
    }

    private String decodeBase64UrlStrict(String cursor) {
        if (cursor == null || cursor.isBlank()) {
            throw new ApiException(ErrorCode.INVALID_CURSOR);
        }
        try {
            byte[] bytes = URL_DECODER.decode(cursor);
            return StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(bytes))
                    .toString();
        } catch (IllegalArgumentException | CharacterCodingException ex) {
            throw new ApiException(ErrorCode.INVALID_CURSOR);
        }
    }
}
