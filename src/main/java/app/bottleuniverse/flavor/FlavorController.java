package app.bottleuniverse.flavor;

import app.bottleuniverse.common.error.ApiException;
import app.bottleuniverse.common.error.ErrorCode;
import app.bottleuniverse.infra.ai.PythonAiGateway;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

@RestController
@RequestMapping("/flavor")
public class FlavorController {

    private final PythonAiGateway aiGateway;

    public FlavorController(PythonAiGateway aiGateway) {
        this.aiGateway = aiGateway;
    }

    public record FlavorVectorizeRequest(@NotNull String text, String category) {
    }

    public record FlavorPositionRequest(String text, Map<String, Integer> scores, String category) {
    }

    @PostMapping("/vectorize")
    public Map<String, Object> vectorize(@Valid @RequestBody FlavorVectorizeRequest request) {
        return aiGateway.vectorizeFlavor(request.text(), request.category());
    }

    @PostMapping("/position")
    public Map<String, Object> position(@RequestBody FlavorPositionRequest request) {
        boolean hasText = request.text() != null && !request.text().isEmpty();
        boolean hasScores = request.scores() != null && !request.scores().isEmpty();
        if (!hasText && !hasScores) {
            throw new ApiException(ErrorCode.TEXT_OR_SCORES_REQUIRED);
        }
        return aiGateway.positionFlavor(request.text(), request.scores(), request.category());
    }
}
