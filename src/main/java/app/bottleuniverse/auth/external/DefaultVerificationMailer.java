package app.bottleuniverse.auth.external;

import app.bottleuniverse.auth.config.AuthProperties;
import app.bottleuniverse.common.error.ApiException;
import app.bottleuniverse.common.error.ErrorCode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.mail.MailException;
import org.springframework.mail.SimpleMailMessage;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.stereotype.Component;
import org.springframework.web.util.UriComponentsBuilder;
import org.springframework.web.util.UriUtils;

import java.net.URI;
import java.nio.charset.StandardCharsets;

@Component
public class DefaultVerificationMailer implements VerificationMailer {

    private static final Logger log = LoggerFactory.getLogger(DefaultVerificationMailer.class);

    private final AuthProperties authProperties;
    private final ObjectProvider<JavaMailSender> mailSenderProvider;

    public DefaultVerificationMailer(
            AuthProperties authProperties,
            ObjectProvider<JavaMailSender> mailSenderProvider
    ) {
        this.authProperties = authProperties;
        this.mailSenderProvider = mailSenderProvider;
    }

    @Override
    public void sendVerificationEmail(String toEmail, String rawToken) {
        String encodedToken = UriUtils.encodeQueryParam(rawToken, StandardCharsets.UTF_8);
        String url = UriComponentsBuilder.fromUri(URI.create(authProperties.getEmailVerificationUrl()))
                .replaceQuery(null)
                .queryParam("token", encodedToken)
                .build(true)
                .toUriString();

        if ("console".equalsIgnoreCase(authProperties.getEmailBackend())) {
            log.info("[email-verification] backend=console to={} url={}", toEmail, url);
            return;
        }
        JavaMailSender mailSender = mailSenderProvider.getIfAvailable();
        if (!"smtp".equalsIgnoreCase(authProperties.getEmailBackend()) || mailSender == null) {
            throw new ApiException(ErrorCode.EMAIL_DELIVERY_FAILED);
        }
        try {
            SimpleMailMessage message = new SimpleMailMessage();
            message.setFrom(authProperties.getEmailFrom());
            message.setTo(toEmail);
            message.setSubject("Bottle Universe 이메일 인증");
            message.setText("다음 링크에서 이메일을 인증해 주세요.\n\n" + url + "\n");
            mailSender.send(message);
        } catch (MailException ex) {
            log.warn("Failed to deliver verification email via SMTP: {}", ex.getMessage());
            throw new ApiException(ErrorCode.EMAIL_DELIVERY_FAILED);
        }
    }
}
