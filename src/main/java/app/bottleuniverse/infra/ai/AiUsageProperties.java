package app.bottleuniverse.infra.ai;

import jakarta.validation.constraints.Min;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

/** 라벨 스캔과 웹 검색을 각각 몇 번까지 쓸 수 있는지. */
@Validated
@ConfigurationProperties(prefix = "app.ai.usage-limit")
public class AiUsageProperties {

    /** 회원 한 명이 하루에 스캔할 수 있는 횟수. */
    @Min(0)
    private int memberDaily = 50;
    /** 같은 IP를 쓰는 비회원이 하루에 스캔할 수 있는 횟수. 0이면 로그인해야 스캔과 웹 검색을 쓸 수 있다. */
    @Min(0)
    private int guestDaily = 10;
    /** 한 사람이 한 달에 웹에서 찾을 수 있는 횟수. */
    @Min(0)
    private int webSearchMonthly = 10;

    public int getMemberDaily() { return memberDaily; }
    public void setMemberDaily(int memberDaily) { this.memberDaily = memberDaily; }
    public int getGuestDaily() { return guestDaily; }
    public void setGuestDaily(int guestDaily) { this.guestDaily = guestDaily; }
    public int getWebSearchMonthly() { return webSearchMonthly; }
    public void setWebSearchMonthly(int webSearchMonthly) { this.webSearchMonthly = webSearchMonthly; }
}
