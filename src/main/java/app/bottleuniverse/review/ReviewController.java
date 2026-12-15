package app.bottleuniverse.review;

import app.bottleuniverse.auth.security.AuthenticatedUser;
import com.fasterxml.jackson.databind.JsonNode;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.Size;
import org.springframework.http.HttpStatus;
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
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@Validated
@RestController
@RequestMapping("/v1")
public class ReviewController {

    private final ReviewService reviewService;

    public ReviewController(ReviewService reviewService) {
        this.reviewService = reviewService;
    }

    @GetMapping("/products/{productId}/reviews")
    public ReviewDtos.ReviewPageOut listProductReviews(
            @PathVariable String productId,
            @RequestParam(defaultValue = "20") @Min(1) @Max(50) int limit,
            @RequestParam(required = false) @Size(max = 200) String cursor
    ) {
        return reviewService.listProductReviews(productId, limit, cursor);
    }

    @PostMapping("/products/{productId}/reviews")
    @ResponseStatus(HttpStatus.CREATED)
    public ReviewDtos.ReviewOut createReview(
            @PathVariable String productId,
            @RequestBody JsonNode body,
            @AuthenticationPrincipal AuthenticatedUser user
    ) {
        return reviewService.createReview(user.id(), productId, body);
    }

    @GetMapping("/products/{productId}/reviews/me")
    public ReviewDtos.ReviewOut getMyReview(
            @PathVariable String productId,
            @AuthenticationPrincipal AuthenticatedUser user
    ) {
        return reviewService.getMyReview(user.id(), productId);
    }

    @PutMapping("/products/{productId}/reviews/me")
    public ReviewDtos.ReviewOut replaceMyReview(
            @PathVariable String productId,
            @RequestBody JsonNode body,
            @AuthenticationPrincipal AuthenticatedUser user
    ) {
        return reviewService.replaceReview(user.id(), productId, body);
    }

    @DeleteMapping("/products/{productId}/reviews/me")
    public ResponseEntity<Void> deleteMyReview(
            @PathVariable String productId,
            @AuthenticationPrincipal AuthenticatedUser user
    ) {
        reviewService.deleteReview(user.id(), productId);
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/products/{productId}/reviews/me/analysis/retry")
    @ResponseStatus(HttpStatus.ACCEPTED)
    public ReviewDtos.ReviewOut retryMyReviewAnalysis(
            @PathVariable String productId,
            @AuthenticationPrincipal AuthenticatedUser user
    ) {
        return reviewService.retryReviewAnalysis(user.id(), productId);
    }

    @GetMapping("/users/me/reviews")
    public ReviewDtos.ReviewPageOut listMyReviews(
            @RequestParam(defaultValue = "20") @Min(1) @Max(50) int limit,
            @RequestParam(required = false) @Size(max = 200) String cursor,
            @AuthenticationPrincipal AuthenticatedUser user
    ) {
        return reviewService.listMyReviews(user.id(), limit, cursor);
    }

    @GetMapping("/products/{productId}/flavor")
    public ReviewDtos.ProductFlavorOut getProductFlavor(@PathVariable String productId) {
        return reviewService.getProductFlavor(productId);
    }
}
