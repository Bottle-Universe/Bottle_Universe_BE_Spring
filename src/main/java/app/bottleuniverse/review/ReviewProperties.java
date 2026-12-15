package app.bottleuniverse.review;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "app.review")
public class ReviewProperties {

    private int flavorMinUserReviews = 3;
    private int recommendMinCommonAxes = 3;
    private double recommendMinSimilarity = 0.8;
    private double recommendOverlapWeight = 0.2;
    private int recommendMaxPerBrand = 2;
    private double recommendSignaturePercentile = 0.9;
    private double recommendSignatureMaxGap = 0.25;
    private double recommendCrossCategoryRatio = 0.34;
    private double recommendTrustBonus = 0.05;
    private int recommendMinCategorySamples = 30;
    private double recommendReasonMaxGap = 0.2;

    // Phase 4 long-review worker defaults
    private int analysisMaxAttempts = 3;
    private int analysisBackoffSeconds = 60;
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
