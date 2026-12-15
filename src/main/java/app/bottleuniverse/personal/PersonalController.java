package app.bottleuniverse.personal;

import app.bottleuniverse.auth.security.AuthenticatedUser;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.Size;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.UUID;

@Validated
@RestController
@RequestMapping("/v1/users/me")
public class PersonalController {

    private final CollectionService collectionService;
    private final ScanHistoryService scanHistoryService;
    private final TasteReportService tasteReportService;

    public PersonalController(
            CollectionService collectionService,
            ScanHistoryService scanHistoryService,
            TasteReportService tasteReportService
    ) {
        this.collectionService = collectionService;
        this.scanHistoryService = scanHistoryService;
        this.tasteReportService = tasteReportService;
    }

    @GetMapping("/products")
    public PersonalDtos.CollectionPageOut listMyProducts(
            @RequestParam(defaultValue = "all") String filter,
            @RequestParam(defaultValue = "20") @Min(1) @Max(50) int limit,
            @RequestParam(required = false) @Size(max = 1024) String cursor,
            @AuthenticationPrincipal AuthenticatedUser user
    ) {
        return collectionService.listCollection(user.id(), filter, limit, cursor);
    }

    @GetMapping("/products/summary")
    public PersonalDtos.CollectionSummaryOut myProductsSummary(
            @AuthenticationPrincipal AuthenticatedUser user
    ) {
        return collectionService.getSummary(user.id());
    }

    @GetMapping("/products/{productId}")
    public PersonalDtos.CollectionStateOut myProductState(
            @PathVariable String productId,
            @AuthenticationPrincipal AuthenticatedUser user
    ) {
        return collectionService.getState(user.id(), productId);
    }

    @PutMapping("/products/{productId}/favorite")
    public PersonalDtos.CollectionStateOut putFavorite(
            @PathVariable String productId,
            @AuthenticationPrincipal AuthenticatedUser user
    ) {
        return collectionService.setFavorite(user.id(), productId);
    }

    @DeleteMapping("/products/{productId}/favorite")
    public PersonalDtos.CollectionStateOut deleteFavorite(
            @PathVariable String productId,
            @AuthenticationPrincipal AuthenticatedUser user
    ) {
        return collectionService.clearFavorite(user.id(), productId);
    }

    @PostMapping("/products/tasted:batch")
    public PersonalDtos.TastedBatchOut putTastedBatch(
            @Valid @RequestBody PersonalDtos.TastedBatchRequest request,
            @AuthenticationPrincipal AuthenticatedUser user
    ) {
        return collectionService.setTastedBatch(user.id(), request);
    }

    @PutMapping("/products/{productId}/tasted")
    public PersonalDtos.CollectionStateOut putTasted(
            @PathVariable String productId,
            @RequestBody(required = false) PersonalDtos.TastedRequest request,
            @AuthenticationPrincipal AuthenticatedUser user
    ) {
        return collectionService.setTasted(user.id(), productId, request != null ? request.tastedAt() : null);
    }

    @DeleteMapping("/products/{productId}/tasted")
    public PersonalDtos.CollectionStateOut deleteTasted(
            @PathVariable String productId,
            @AuthenticationPrincipal AuthenticatedUser user
    ) {
        return collectionService.clearTasted(user.id(), productId);
    }

    @GetMapping("/taste-report")
    public PersonalDtos.TasteReportOut myTasteReport(@AuthenticationPrincipal AuthenticatedUser user) {
        return tasteReportService.getTasteReport(user.id());
    }

    @GetMapping("/scans")
    public PersonalDtos.ScanPageOut listMyScans(
            @RequestParam(defaultValue = "20") @Min(1) @Max(50) int limit,
            @RequestParam(required = false) @Size(max = 1024) String cursor,
            @AuthenticationPrincipal AuthenticatedUser user
    ) {
        return scanHistoryService.listScans(user.id(), limit, cursor);
    }

    @DeleteMapping("/scans/{scanId}")
    public ResponseEntity<Void> deleteMyScan(
            @PathVariable UUID scanId,
            @AuthenticationPrincipal AuthenticatedUser user
    ) {
        scanHistoryService.deleteScan(user.id(), scanId);
        return ResponseEntity.noContent().build();
    }
}
