package app.bottleuniverse.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Python AI 내부 서비스 및 BizRouter 게이트웨이 설정.
 */
@ConfigurationProperties(prefix = "app.ai")
public record AiProperties(
        PythonService pythonService,
        Gateway gateway
) {

    public record PythonService(
            String baseUrl,
            String internalToken
    ) {
    }

    public record Gateway(
            String provider,
            String baseUrl,
            String apiKey,
            String reviewAnalysisModel,
            String reviewAnalysisEffort
    ) {
    }
}
