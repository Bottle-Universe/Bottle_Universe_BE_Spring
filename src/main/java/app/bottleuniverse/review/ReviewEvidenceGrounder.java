package app.bottleuniverse.review;

import app.bottleuniverse.flavor.FlavorAxes;
import app.bottleuniverse.infra.ai.PythonAiGateway;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * {@code Bottle_Universe_BE/bottleuniverse/reviews/analysis.py}의 {@code ground_scores} 1:1 이식.
 * LLM이 추출한 각 축 점수의 인용 구절({@code evidence})이 실제 리뷰 원문에 존재하는지 검증하여
 * 근거 없는 할루시네이션 점수를 차단한다.
 */
@Component
public class ReviewEvidenceGrounder {

    private static final int MIN_EVIDENCE_LENGTH = 2;
    private static final Pattern MULTI_SPACE = Pattern.compile("\\s+");

    public record GroundedAnalysis(
            Map<String, Integer> scores,
            Map<String, String> evidence,
            List<String> droppedAxes,
            String modelName,
            String promptVersion
    ) {
        public boolean hasAnyScore() {
            return scores.values().stream().anyMatch(v -> v != null);
        }
    }

    public GroundedAnalysis ground(String body, PythonAiGateway.ReviewAnalysisRawResponse raw) {
        if (raw == null || raw.flavors() == null) {
            throw new PythonAiGateway.ReviewAnalysisException("invalid_llm_output", false);
        }
        String haystack = squash(body);
        Map<String, Integer> scores = FlavorAxes.emptyScores();
        Map<String, String> evidence = new LinkedHashMap<>();
        List<String> dropped = new ArrayList<>();
        Set<String> seen = new HashSet<>();

        for (PythonAiGateway.RawFlavorClaim claim : raw.flavors()) {
            if (claim == null || claim.axis() == null || !FlavorAxes.AXIS_SET.contains(claim.axis())) {
                throw new PythonAiGateway.ReviewAnalysisException("invalid_llm_output", false);
            }
            Integer score = claim.score();
            if (score == null || score < FlavorAxes.SCORE_MIN || score > FlavorAxes.SCORE_MAX) {
                throw new PythonAiGateway.ReviewAnalysisException("invalid_llm_output", false);
            }
            if (!seen.add(claim.axis())) {
                continue;
            }
            String quote = claim.evidence();
            String squashedQuote = quote != null ? squash(quote) : "";
            if (squashedQuote.length() < MIN_EVIDENCE_LENGTH || !haystack.contains(squashedQuote)) {
                dropped.add(claim.axis());
                continue;
            }
            scores.put(claim.axis(), score);
            evidence.put(claim.axis(), quote.strip());
        }
        return new GroundedAnalysis(scores, evidence, dropped, raw.modelName(), raw.promptVersion());
    }

    static String squash(String text) {
        if (text == null) {
            return "";
        }
        return MULTI_SPACE.matcher(text).replaceAll(" ").strip().toLowerCase(Locale.ROOT);
    }
}
