package app.bottleuniverse.auth.external;

public interface VerificationMailer {

    void sendVerificationEmail(String toEmail, String rawToken);
}
