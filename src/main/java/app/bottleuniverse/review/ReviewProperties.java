package app.bottleuniverse.review;

import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

@Validated
@ConfigurationProperties(prefix = "app.review")
public class ReviewProperties {

    @Min(1)
    private int flavorMinUserReviews = 3;
    @Min(1)
    @Max(15)
    private int recommendMinCommonAxes = 3;
    @DecimalMin("0.0")
    @DecimalMax("1.0")
    private double recommendMinSimilarity = 0.8;
    @DecimalMin("0.0")
    @DecimalMax("1.0")
    private double recommendOverlapWeight = 0.2;
    @Min(1)
    private int recommendMaxPerBrand = 2;
    @DecimalMin("0.0")
    @DecimalMax("1.0")
    private double recommendSignaturePercentile = 0.9;
    @DecimalMin("0.0")
    @DecimalMax("1.0")
    private double recommendSignatureMaxGap = 0.25;
    @DecimalMin("0.0")
    @DecimalMax("1.0")
    private double recommendCrossCategoryRatio = 0.34;
    @DecimalMin("0.0")
    @DecimalMax("1.0")
    private double recommendTrustBonus = 0.05;
    @DecimalMin("0.0")
    @DecimalMax("1.0")
    private double recommendShowableBonus = 0.05;
    @DecimalMin("0.0")
    @DecimalMax("15.0")
    private double recommendUnseenAxes = 2.0;
    @DecimalMin("0.0")
    @DecimalMax("1.0")
    private double recommendWineKindBonus = 0.03;
    @Min(1)
    private int recommendMinCategorySamples = 30;
    @DecimalMin("0.0")
    @DecimalMax("1.0")
    private double recommendReasonMaxGap = 0.2;

    // Phase 4 long-review worker defaults
    @Min(1)
    private int analysisMaxAttempts = 3;
    @Min(1)
    private int analysisBackoffSeconds = 60;
    @Min(30)
    private int analysisLeaseSeconds = 300;

    public int getFlavorMinUserReviews() { return flavorMinUserReviews; }
    public void setFlavorMinUserReviews(int flavorMinUserReviews) { this.flavorMinUserReviews = flavorMinUserReviews; }
    public int getRecommendMinCommonAxes() { return recommendMinCommonAxes; }
    public void setRecommendMinCommonAxes(int recommendMinCommonAxes) { this.recommendMinCommonAxes = recommendMinCommonAxes; }
    public double getRecommendMinSimilarity() { return recommendMinSimilarity; }
    public void setRecommendMinSimilarity(double recommendMinSimilarity) { this.recommendMinSimilarity = recommendMinSimilarity; }
    public double getRecommendOverlapWeight() { return recommendOverlapWeight; }
    public void setRecommendOverlapWeight(double recommendOverlapWeight) { this.recommendOverlapWeight = recommendOverlapWeight; }
    public int getRecommendMaxPerBrand() { return recommendMaxPerBrand; }
    public void setRecommendMaxPerBrand(int recommendMaxPerBrand) { this.recommendMaxPerBrand = recommendMaxPerBrand; }
    public double getRecommendSignaturePercentile() { return recommendSignaturePercentile; }
    public void setRecommendSignaturePercentile(double recommendSignaturePercentile) { this.recommendSignaturePercentile = recommendSignaturePercentile; }
    public double getRecommendSignatureMaxGap() { return recommendSignatureMaxGap; }
    public void setRecommendSignatureMaxGap(double recommendSignatureMaxGap) { this.recommendSignatureMaxGap = recommendSignatureMaxGap; }
    public double getRecommendCrossCategoryRatio() { return recommendCrossCategoryRatio; }
    public void setRecommendCrossCategoryRatio(double recommendCrossCategoryRatio) { this.recommendCrossCategoryRatio = recommendCrossCategoryRatio; }
    public double getRecommendTrustBonus() { return recommendTrustBonus; }
    public void setRecommendTrustBonus(double recommendTrustBonus) { this.recommendTrustBonus = recommendTrustBonus; }
    public double getRecommendShowableBonus() { return recommendShowableBonus; }
    public void setRecommendShowableBonus(double recommendShowableBonus) { this.recommendShowableBonus = recommendShowableBonus; }
    public double getRecommendUnseenAxes() { return recommendUnseenAxes; }
    public void setRecommendUnseenAxes(double recommendUnseenAxes) { this.recommendUnseenAxes = recommendUnseenAxes; }
    public double getRecommendWineKindBonus() { return recommendWineKindBonus; }
    public void setRecommendWineKindBonus(double recommendWineKindBonus) { this.recommendWineKindBonus = recommendWineKindBonus; }
    public int getRecommendMinCategorySamples() { return recommendMinCategorySamples; }
    public void setRecommendMinCategorySamples(int recommendMinCategorySamples) { this.recommendMinCategorySamples = recommendMinCategorySamples; }
    public double getRecommendReasonMaxGap() { return recommendReasonMaxGap; }
    public void setRecommendReasonMaxGap(double recommendReasonMaxGap) { this.recommendReasonMaxGap = recommendReasonMaxGap; }
    public int getAnalysisMaxAttempts() { return analysisMaxAttempts; }
    public void setAnalysisMaxAttempts(int analysisMaxAttempts) { this.analysisMaxAttempts = analysisMaxAttempts; }
    public int getAnalysisBackoffSeconds() { return analysisBackoffSeconds; }
    public void setAnalysisBackoffSeconds(int analysisBackoffSeconds) { this.analysisBackoffSeconds = analysisBackoffSeconds; }
    public int getAnalysisLeaseSeconds() { return analysisLeaseSeconds; }
    public void setAnalysisLeaseSeconds(int analysisLeaseSeconds) { this.analysisLeaseSeconds = analysisLeaseSeconds; }
}
