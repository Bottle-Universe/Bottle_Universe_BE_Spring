package app.bottleuniverse.lookup;

import app.bottleuniverse.auth.security.AuthenticatedUser;
import app.bottleuniverse.common.error.ApiException;
import app.bottleuniverse.common.error.ErrorCode;
import app.bottleuniverse.common.error.ErrorResponse;
import app.bottleuniverse.common.error.RateLimitExceededException;
import app.bottleuniverse.infra.ai.AiUsageLimiter;
import app.bottleuniverse.infra.ai.PythonAiGateway;
import app.bottleuniverse.personal.ScanHistoryService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.Valid;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RequestPart;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

@RestController
public class LookupController {

    private final HybridLookupService lookupService;
    private final PythonAiGateway aiGateway;
    private final AiUsageLimiter usageLimiter;
    private final ScanHistoryService scanHistoryService;

    public LookupController(
            HybridLookupService lookupService,
            PythonAiGateway aiGateway,
            AiUsageLimiter usageLimiter,
            ScanHistoryService scanHistoryService
    ) {
        this.lookupService = lookupService;
        this.aiGateway = aiGateway;
        this.usageLimiter = usageLimiter;
        this.scanHistoryService = scanHistoryService;
    }

    @PostMapping("/lookup")
    public Map<String, Object> lookup(
            @RequestBody(required = false) LookupModels.ExtractionRequest request,
            @AuthenticationPrincipal AuthenticatedUser user,
            HttpServletRequest httpRequest,
            HttpServletResponse response
    ) {
        response.setHeader(HttpHeaders.CACHE_CONTROL, CacheControl.noStore().getHeaderValue());
        LookupModels.LabelExtraction ex = request != null
                ? request.toExtraction()
                : new LookupModels.LabelExtraction(null, null, null, null, null, null, null, null, null, null);
        AiUsageLimiter.Caller caller = AiUsageLimiter.Caller.of(user, httpRequest);
        Map<String, Object> result = lookupService.lookup(ex, request != null ? request.webSearch() : null, caller);
        putWebSearchesLeft(result, caller);
        return result;
    }

    @PostMapping(value = "/scan", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public Map<String, Object> scan(
            @RequestPart(value = "image", required = false) MultipartFile image,
            @RequestParam(required = false) String producer,
            @RequestParam(required = false) String expression,
            @RequestParam(required = false) String age,
            @RequestParam(required = false) Double abv,
            @RequestParam(required = false) String cask,
            @RequestParam(required = false) String vintage,
            @AuthenticationPrincipal AuthenticatedUser user,
            HttpServletRequest httpRequest,
            HttpServletResponse response
    ) throws IOException {
        response.setHeader(HttpHeaders.CACHE_CONTROL, CacheControl.noStore().getHeaderValue());
        lookupService.requireCatalogReady();

        Map<String, Object> hint = new LinkedHashMap<>();
        if (producer != null) hint.put("producer", producer);
        if (expression != null) hint.put("expression", expression);
        if (age != null) hint.put("age", age);
        if (abv != null) hint.put("abv", abv);
        if (cask != null) hint.put("cask", cask);
        if (vintage != null) hint.put("vintage", vintage);

        AiUsageLimiter.Caller caller = AiUsageLimiter.Caller.of(user, httpRequest);
        LookupModels.LabelExtraction ex;
        if (image == null) {
            // 힌트 전용 스캔은 aiVision CircuitBreaker/Bulkhead 진입 전에 분기해 HALF_OPEN 판정을 오염시키지 않는다.
            ex = buildHintOnlyExtraction(hint);
        } else {
            byte[] imageBytes = image.getBytes();
            String detectedMime = validateAndDetectImageMime(imageBytes, "image");
            useLabelScan(caller);
            ex = aiGateway.extractLabel(imageBytes, detectedMime, hint);
        }
        return scanResponse(ex, user, caller);
    }

    @PostMapping("/scan_base64")
    public Map<String, Object> scanBase64(
            @Valid @RequestBody LookupModels.ScanBase64Request request,
            @AuthenticationPrincipal AuthenticatedUser user,
            HttpServletRequest httpRequest,
            HttpServletResponse response
    ) {
        response.setHeader(HttpHeaders.CACHE_CONTROL, CacheControl.noStore().getHeaderValue());
        lookupService.requireCatalogReady();
        byte[] imageBytes = decodeStrictBase64Image(request.imageBase64());
        String detectedMime = validateAndDetectImageMime(imageBytes, "image_base64");
        AiUsageLimiter.Caller caller = AiUsageLimiter.Caller.of(user, httpRequest);
        useLabelScan(caller);
        LookupModels.LabelExtraction ex;
        try {
            ex = aiGateway.extractLabel(imageBytes, detectedMime, Map.of());
        } catch (PythonAiGateway.VisionInvalidImageException invalidEx) {
            throw invalidImageException("image_base64", "invalid_image");
        }
        return scanResponse(ex, user, caller);
    }

    private Map<String, Object> scanResponse(
            LookupModels.LabelExtraction ex, AuthenticatedUser user, AiUsageLimiter.Caller caller
    ) {
        Map<String, Object> result = lookupService.lookupCatalogChecked(ex);
        Map<String, Object> exMap = ex.toMap();
        UUID scanId = scanHistoryService.recordScanSafely(user != null ? user.id() : null, exMap, result);

        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("extraction", exMap);
        resp.put("result", result);
        resp.put("scan_id", scanId);
        putWebSearchesLeft(resp, caller);
        return resp;
    }

    /** 앱은 '웹에서 찾기' 버튼 옆에 이번 달에 남은 횟수를 보여준다. */
    private void putWebSearchesLeft(Map<String, Object> response, AiUsageLimiter.Caller caller) {
        response.put("web_searches_left", usageLimiter.left(AiUsageLimiter.Feature.WEB_SEARCH, caller));
    }

    private void useLabelScan(AiUsageLimiter.Caller caller) {
        AiUsageLimiter.Decision decision = usageLimiter.use(AiUsageLimiter.Feature.LABEL_SCAN, caller);
        switch (decision.outcome()) {
            case ALLOWED -> {
            }
            case LOGIN_REQUIRED -> throw new ApiException(ErrorCode.MISSING_ACCESS_TOKEN);
            case LIMIT_REACHED -> throw new RateLimitExceededException(decision.retryAfterSeconds());
        }
    }

    private static LookupModels.LabelExtraction buildHintOnlyExtraction(Map<String, Object> hint) {
        if (hint == null || hint.isEmpty()) {
            return new LookupModels.LabelExtraction(null, null, null, null, null, null, null, null, null, null);
        }
        return new LookupModels.LabelExtraction(
                nullableStr(hint.get("producer")),
                nullableStr(hint.get("brand")),
                nullableStr(hint.get("expression")),
                nullableStr(hint.get("age")),
                hint.get("abv") instanceof Number n ? n.doubleValue() : null,
                nullableStr(hint.get("cask")),
                nullableStr(hint.get("vintage")),
                nullableStr(hint.get("category")),
                nullableStr(hint.get("country")),
                hint.get("confidence") instanceof Number n ? n.doubleValue() : 0.9
        );
    }

    private static byte[] decodeStrictBase64Image(String raw) {
        if (raw == null) {
            throw invalidImageException("image_base64", "missing");
        }
        String trimmed = raw.strip();
        if (trimmed.isEmpty()) {
            throw invalidImageException("image_base64", "invalid_image");
        }
        if (trimmed.toLowerCase(Locale.ROOT).startsWith("data:")) {
            int commaIdx = trimmed.indexOf(',');
            if (commaIdx < 0) {
                throw invalidImageException("image_base64", "invalid_image");
            }
            trimmed = trimmed.substring(commaIdx + 1).strip();
        }
        String normalized = stripLineBreaks(trimmed);
        if (normalized.isEmpty()) {
            throw invalidImageException("image_base64", "invalid_image");
        }
        try {
            byte[] decoded = Base64.getDecoder().decode(normalized);
            if (decoded.length == 0) {
                throw invalidImageException("image_base64", "invalid_image");
            }
            return decoded;
        } catch (IllegalArgumentException ex) {
            throw invalidImageException("image_base64", "invalid_image");
        }
    }

    private static String stripLineBreaks(String input) {
        StringBuilder sb = new StringBuilder(input.length());
        for (int i = 0; i < input.length(); i++) {
            char c = input.charAt(i);
            if (c != '\r' && c != '\n') {
                sb.append(c);
            }
        }
        return sb.toString();
    }

    private static String validateAndDetectImageMime(byte[] bytes, String fieldName) {
        String detected = detectSupportedImageMime(bytes);
        if (detected == null) {
            throw invalidImageException(fieldName, "invalid_image");
        }
        return detected;
    }

    static String detectSupportedImageMime(byte[] bytes) {
        if (bytes == null || bytes.length < 3) {
            return null;
        }
        // JPEG: FF D8 FF (JFIF/EXIF/SOF/DQT 등 모든 표준 JPEG)
        if ((bytes[0] & 0xFF) == 0xFF && (bytes[1] & 0xFF) == 0xD8 && (bytes[2] & 0xFF) == 0xFF) {
            return "image/jpeg";
        }
        // PNG: 89 50 4E 47 0D 0A 1A 0A
        if (bytes.length >= 8
                && (bytes[0] & 0xFF) == 0x89 && bytes[1] == 'P' && bytes[2] == 'N' && bytes[3] == 'G'
                && bytes[4] == 0x0D && bytes[5] == 0x0A && bytes[6] == 0x1A && bytes[7] == 0x0A) {
            return "image/png";
        }
        // GIF: GIF87a or GIF89a
        if (bytes.length >= 6
                && bytes[0] == 'G' && bytes[1] == 'I' && bytes[2] == 'F' && bytes[3] == '8'
                && (bytes[4] == '7' || bytes[4] == '9') && bytes[5] == 'a') {
            return "image/gif";
        }
        // WebP: RIFF....WEBP
        if (bytes.length >= 12
                && bytes[0] == 'R' && bytes[1] == 'I' && bytes[2] == 'F' && bytes[3] == 'F'
                && bytes[8] == 'W' && bytes[9] == 'E' && bytes[10] == 'B' && bytes[11] == 'P') {
            return "image/webp";
        }
        return null;
    }

    private static ApiException invalidImageException(String fieldName, String type) {
        return new ApiException(
                ErrorCode.VALIDATION_ERROR,
                List.of(new ErrorResponse.ErrorField(List.of("body", fieldName), type))
        );
    }

    private static String nullableStr(Object o) {
        if (o == null) {
            return null;
        }
        String s = String.valueOf(o).strip();
        return s.isEmpty() ? null : s;
    }
}
