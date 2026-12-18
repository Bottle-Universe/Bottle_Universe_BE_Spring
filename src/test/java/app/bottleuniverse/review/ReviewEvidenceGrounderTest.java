package app.bottleuniverse.review;

import app.bottleuniverse.infra.ai.PythonAiGateway;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ReviewEvidenceGrounderTest {

    private final ReviewEvidenceGrounder grounder = new ReviewEvidenceGrounder();

    @Test
    void keepsOnlyVerbatimGroundedAxesAndDropsHallucinationsAndShortQuotes() {
        String body = "강렬한  피트   스모키 향과 달콤한 Vanilla 여운이 길게 남습니다.";
        var raw = new PythonAiGateway.ReviewAnalysisRawResponse(
                List.of(
                        new PythonAiGateway.RawFlavorClaim("peat_smoky", 9, "피트 스모키"), // whitespace-normalized match!
                        new PythonAiGateway.RawFlavorClaim("oak_vanilla", 7, "vanilla 여운"), // case-insensitive match!
                        new PythonAiGateway.RawFlavorClaim("peat_smoky", 3, "피트 스모키"), // duplicate axis ignored (keeps first=9)
                        new PythonAiGateway.RawFlavorClaim("fruity", 8, "상큼한 청사과"), // hallucination -> dropped
                        new PythonAiGateway.RawFlavorClaim("sweet", 5, "달") // < 2 chars -> dropped
                ),
                "anthropic/claude-opus-5.5",
                "review-flavor-v2"
        );

        var grounded = grounder.ground(body, raw);
        assertThat(grounded.scores().get("peat_smoky")).isEqualTo(9);
        assertThat(grounded.scores().get("oak_vanilla")).isEqualTo(7);
        assertThat(grounded.scores().get("fruity")).isNull();
        assertThat(grounded.scores().get("sweet")).isNull();
        assertThat(grounded.droppedAxes()).containsExactly("fruity", "sweet");
        assertThat(grounded.evidence()).containsKeys("peat_smoky", "oak_vanilla");
    }

    @Test
    void rejectsUnknownAxisOrOutOfRangeScoreAsInvalidLlmOutput() {
        var badAxis = new PythonAiGateway.ReviewAnalysisRawResponse(
                List.of(new PythonAiGateway.RawFlavorClaim("unknown_axis", 5, "피트")),
                "anthropic/claude-opus-5.5", "v2"
        );
        assertThatThrownBy(() -> grounder.ground("피트 향이 진합니다", badAxis))
                .isInstanceOf(PythonAiGateway.ReviewAnalysisException.class)
                .extracting("code", "retryable")
                .containsExactly("invalid_llm_output", false);

        var badScore = new PythonAiGateway.ReviewAnalysisRawResponse(
                List.of(new PythonAiGateway.RawFlavorClaim("peat_smoky", 11, "피트")),
                "anthropic/claude-opus-5.5", "v2"
        );
        assertThatThrownBy(() -> grounder.ground("피트 향이 진합니다", badScore))
                .isInstanceOf(PythonAiGateway.ReviewAnalysisException.class)
                .extracting("code", "retryable")
                .containsExactly("invalid_llm_output", false);
    }
}
