package app.bottleuniverse.recommend;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@Validated
@RestController
@RequestMapping("/v1")
public class RecommendController {

    private final RecommendService recommendService;

    public RecommendController(RecommendService recommendService) {
        this.recommendService = recommendService;
    }

    @GetMapping("/products/{productId}/recommendations")
    public RecommendDtos.RecommendationsOut getRecommendations(
            @PathVariable String productId,
            @RequestParam(defaultValue = "10") @Min(1) @Max(30) int limit
    ) {
        return recommendService.getRecommendations(productId, limit);
    }
}
