package app.bottleuniverse.auth.service;

import app.bottleuniverse.common.error.ApiException;
import app.bottleuniverse.common.error.ErrorCode;

import java.util.List;

/**
 * 새 소셜 로그인(provider+subject 미연결)의 검증된 이메일이 기존 계정과 겹칠 때 자동 연결 대신 반환하는 예외.
 * 응답에는 기존 가입 수단 종류({@code email}, {@code google}, {@code kakao}, {@code apple})만 포함하며
 * 이메일·닉네임·사용자 ID 등 개인정보는 절대 포함하지 않는다.
 */
public class AccountExistsWithDifferentMethodException extends ApiException {

    private final List<String> existingProviders;

    public AccountExistsWithDifferentMethodException(List<String> existingProviders) {
        super(ErrorCode.ACCOUNT_EXISTS_WITH_DIFFERENT_METHOD);
        this.existingProviders = existingProviders == null ? List.of() : List.copyOf(existingProviders);
    }

    public List<String> existingProviders() {
        return existingProviders;
    }
}
