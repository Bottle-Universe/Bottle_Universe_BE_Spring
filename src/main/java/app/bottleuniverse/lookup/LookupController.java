package app.bottleuniverse.lookup;

import app.bottleuniverse.auth.security.AuthenticatedUser;
import app.bottleuniverse.infra.ai.PythonAiGateway;
import app.bottleuniverse.personal.ScanHistoryService;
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
import java.util.Map;
import java.util.UUID;

@RestController
public class LookupController {

    private final HybridLookupService lookupService;
    private final PythonAiGateway aiGateway;
    private final ScanHistoryService scanHistoryService;

    public LookupController(
            HybridLookupService lookupService,
            PythonAiGateway aiGateway,
            ScanHistoryService scanHistoryService
    ) {
        this.lookupService = lookupService;
        this.aiGateway = aiGateway;
        this.scanHistoryService = scanHistoryService;
    }

    @PostMapping("/lookup")
    public Map<String, Object> lookup(
            @RequestBody(required = false) LookupModels.ExtractionRequest request,
            HttpServletResponse response
    ) {
        response.setHeader(HttpHeaders.CACHE_CONTROL, CacheControl.noStore().getHeaderValue());
        LookupModels.LabelExtraction ex = request != null
                ? request.toExtraction()
                : new LookupModels.LabelExtraction(null, null, null, null, null, null, null, null, null, null);
        return lookupService.lookup(ex);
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
            HttpServletResponse response
    ) throws IOException {
        response.setHeader(HttpHeaders.CACHE_CONTROL, CacheControl.noStore().getHeaderValue());
        lookupService.requireCatalogReady();
        byte[] imageBytes = (image != null && !image.isEmpty()) ? image.getBytes() : null;
        String mime = image != null ? image.getContentType() : null;

        Map<String, Object> hint = new LinkedHashMap<>();
        if (producer != null) hint.put("producer", producer);
        if (expression != null) hint.put("expression", expression);
        if (age != null) hint.put("age", age);
        if (abv != null) hint.put("abv", abv);
        if (cask != null) hint.put("cask", cask);
        if (vintage != null) hint.put("vintage", vintage);

        LookupModels.LabelExtraction ex = aiGateway.extractLabel(imageBytes, mime, hint);
        Map<String, Object> result = lookupService.lookupCatalogChecked(ex);
        Map<String, Object> exMap = ex.toMap();
        UUID scanId = scanHistoryService.recordScanSafely(user != null ? user.id() : null, exMap, result);

        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("extraction", exMap);
        resp.put("result", result);
        resp.put("scan_id", scanId);
        return resp;
    }

    @PostMapping("/scan_base64")
    public Map<String, Object> scanBase64(
            @Valid @RequestBody LookupModels.ScanBase64Request request,
            @AuthenticationPrincipal AuthenticatedUser user,
            HttpServletResponse response
    ) {
        response.setHeader(HttpHeaders.CACHE_CONTROL, CacheControl.noStore().getHeaderValue());
        lookupService.requireCatalogReady();
        byte[] imageBytes = decodeBase64Image(request.imageBase64());
        LookupModels.LabelExtraction ex = aiGateway.extractLabel(imageBytes, request.mime(), Map.of());
        Map<String, Object> result = lookupService.lookupCatalogChecked(ex);
        Map<String, Object> exMap = ex.toMap();
        UUID scanId = scanHistoryService.recordScanSafely(user != null ? user.id() : null, exMap, result);

        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("extraction", exMap);
        resp.put("result", result);
        resp.put("scan_id", scanId);
        return resp;
    }

    private static byte[] decodeBase64Image(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String trimmed = raw.strip();
        if (trimmed.startsWith("data:") && trimmed.contains(",")) {
            trimmed = trimmed.substring(trimmed.indexOf(',') + 1);
        }
        try {
            return Base64.getDecoder().decode(trimmed);
        } catch (IllegalArgumentException ex) {
            return null;
        }
    }
}
