package app.bottleuniverse.contract;

import app.bottleuniverse.common.error.ApiException;
import app.bottleuniverse.common.error.ErrorCode;
import app.bottleuniverse.common.error.GlobalExceptionHandler;
import app.bottleuniverse.config.CorsProperties;
import app.bottleuniverse.config.SecurityConfig;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.security.test.context.support.WithMockUser;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.sql.SQLException;

import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.not;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@WebMvcTest(controllers = ErrorEnvelopeContractTest.ProbeController.class)
@Import({
        GlobalExceptionHandler.class,
        SecurityConfig.class,
        ErrorEnvelopeContractTest.ProbeController.class,
        ErrorEnvelopeContractTest.TestPropsConfig.class
})
@TestPropertySource(properties = "app.cors.allowed-origins=http://localhost:8081")
class ErrorEnvelopeContractTest {

    @Autowired
    private MockMvc mockMvc;

    @EnableConfigurationProperties(CorsProperties.class)
    static class TestPropsConfig {
    }

    record SamplePayload(
            @Email @NotBlank String email,
            @Size(min = 10, max = 128) String password,
            @NotBlank String displayName
    ) {
    }

    @RestController
    static class ProbeController {

        @PostMapping("/probe/validate")
        String validate(@Valid @RequestBody SamplePayload payload) {
            return "ok";
        }

        @GetMapping("/probe/conflict")
        String conflict() {
            throw new ApiException(ErrorCode.EMAIL_ALREADY_REGISTERED);
        }

        @GetMapping("/probe/query")
        String query(@RequestParam int limit) {
            return String.valueOf(limit);
        }

        @GetMapping("/probe/boom")
        String boom() {
            throw new RuntimeException("sensitive internal stack detail");
        }

        @GetMapping("/probe/db-boom")
        String dbBoom() {
            SQLException sqlEx = new SQLException(
                    "ERROR: duplicate key value violates unique constraint \"users_email_key\" Detail: Key (email)=(pii-leak@example.com) already exists.",
                    "23505"
            );
            org.hibernate.exception.ConstraintViolationException hibernateEx =
                    new org.hibernate.exception.ConstraintViolationException("could not execute statement", sqlEx, "users_email_key");
            throw new DataIntegrityViolationException("could not execute statement; SQL [n/a]", hibernateEx);
        }
    }

    @Test
    @WithMockUser
    void validationErrorReturns422WithSnakeCaseLocationsAndNeverLeaksInput() throws Exception {
        String body = """
                {
                  "email": "not-an-email",
                  "password": "short-secret-pw",
                  "display_name": ""
                }
                """;

        mockMvc.perform(post("/probe/validate")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.error.code").value("validation_error"))
                .andExpect(jsonPath("$.error.message").value("Request validation failed"))
                .andExpect(jsonPath("$.error.fields[*].location[1]", hasItem("email")))
                .andExpect(jsonPath("$.error.fields[*].location[1]", hasItem("display_name")))
                .andExpect(result -> {
                    String responseBody = result.getResponse().getContentAsString();
                    org.assertj.core.api.Assertions.assertThat(responseBody)
                            .doesNotContain("short-secret-pw")
                            .doesNotContain("not-an-email");
                });
    }

    @Test
    @WithMockUser
    void invalidJsonReturns422ValidationError() throws Exception {
        mockMvc.perform(post("/probe/validate")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{broken"))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.error.code").value("validation_error"))
                .andExpect(jsonPath("$.error.fields[0].location[0]").value("body"))
                .andExpect(jsonPath("$.error.fields[0].type").value("json_invalid"));
    }

    @Test
    @WithMockUser
    void missingQueryParamReturns422ValidationError() throws Exception {
        mockMvc.perform(get("/probe/query"))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.error.code").value("validation_error"))
                .andExpect(jsonPath("$.error.fields[0].location[0]").value("query"))
                .andExpect(jsonPath("$.error.fields[0].location[1]").value("limit"))
                .andExpect(jsonPath("$.error.fields[0].type").value("missing"));
    }

    @Test
    @WithMockUser
    void apiExceptionReturnsConfiguredStatusWithoutFields() throws Exception {
        mockMvc.perform(get("/probe/conflict"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error.code").value("email_already_registered"))
                .andExpect(jsonPath("$.error.message").value("Email is already registered"))
                .andExpect(jsonPath("$.error.fields").doesNotExist());
    }

    @Test
    @WithMockUser
    void methodNotAllowedReturns405Envelope() throws Exception {
        mockMvc.perform(get("/probe/validate"))
                .andExpect(status().isMethodNotAllowed())
                .andExpect(jsonPath("$.error.code").value("method_not_allowed"));
    }

    @Test
    @WithMockUser
    void unhandled500IncludesCorsHeaderForAllowedOriginAndHidesInternalDetail() throws Exception {
        mockMvc.perform(get("/probe/boom")
                        .header(HttpHeaders.ORIGIN, "http://localhost:8081"))
                .andExpect(status().isInternalServerError())
                .andExpect(header().string(HttpHeaders.ACCESS_CONTROL_ALLOW_ORIGIN, "http://localhost:8081"))
                .andExpect(header().string(HttpHeaders.VARY, containsString("Origin")))
                .andExpect(jsonPath("$.error.code").value("internal_server_error"))
                .andExpect(jsonPath("$.error.message", not(containsString("sensitive internal"))));
    }

    @Test
    void unauthenticatedRequestReturns401MissingAccessTokenEnvelope() throws Exception {
        mockMvc.perform(get("/probe/conflict"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.error.code").value("missing_access_token"))
                .andExpect(jsonPath("$.error.message").value("Access token is required"));
    }

    @Test
    @WithMockUser
    void unhandledDatabaseExceptionLogsOnlyValueFreeMetadataAndNeverDetailPii() throws Exception {
        Logger handlerLogger = (Logger) LoggerFactory.getLogger(GlobalExceptionHandler.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        handlerLogger.addAppender(appender);
        try {
            mockMvc.perform(get("/probe/db-boom").header("X-Request-Id", "req-db-123"))
                    .andExpect(status().isInternalServerError())
                    .andExpect(jsonPath("$.error.code").value("internal_server_error"));

            String logs = appender.list.stream()
                    .map(ev -> ev.getFormattedMessage() + (ev.getThrowableProxy() != null ? ev.getThrowableProxy().getMessage() : ""))
                    .reduce("", (a, b) -> a + "\n" + b);
            org.assertj.core.api.Assertions.assertThat(logs)
                    .contains("sql_state=23505")
                    .contains("constraint=users_email_key")
                    .contains("request_id=req-db-123")
                    .doesNotContain("pii-leak@example.com")
                    .doesNotContain("Detail:");
        } finally {
            handlerLogger.detachAppender(appender);
        }
    }
}
