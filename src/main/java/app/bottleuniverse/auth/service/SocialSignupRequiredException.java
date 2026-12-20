package app.bottleuniverse.auth.service;

import app.bottleuniverse.common.error.ApiException;
import app.bottleuniverse.common.error.ErrorCode;

public class SocialSignupRequiredException extends ApiException {

    private final String signupToken;

    public SocialSignupRequiredException(String signupToken) {
        super(ErrorCode.NICKNAME_REQUIRED);
        this.signupToken = signupToken;
    }

    public String signupToken() {
        return signupToken;
    }
}
