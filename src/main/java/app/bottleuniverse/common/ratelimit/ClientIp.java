package app.bottleuniverse.common.ratelimit;

import jakarta.servlet.http.HttpServletRequest;

import java.util.regex.Pattern;

/**
 * 요청 횟수를 셀 때 쓰는 클라이언트 IP.
 *
 * <p>클라이언트 스푸핑 방지를 위해 {@code X-Forwarded-For}를 직접 신뢰하지 않고,
 * Tomcat {@code RemoteIpValve}({@code server.forward-headers-strategy=native})가
 * 신뢰 프록시 대역 검증을 마친 {@link HttpServletRequest#getRemoteAddr()}만 사용한다.
 */
public final class ClientIp {

    private static final Pattern SAFE_IP_CHARS = Pattern.compile("^[0-9a-fA-F:.]{2,45}$");

    private ClientIp() {
    }

    public static String of(HttpServletRequest request) {
        String remoteAddr = request.getRemoteAddr();
        if (remoteAddr == null || !SAFE_IP_CHARS.matcher(remoteAddr).matches()) {
            return "unknown";
        }
        return remoteAddr;
    }
}
