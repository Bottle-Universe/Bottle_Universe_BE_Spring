package app.bottleuniverse.lookup;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class KoreanLabelNameTest {

    @Test
    void makerThatIsNotPartOfTheNameIsLeftOut() {
        KoreanLabelName name = read("오비맥주", "카스", "프레시", null, null);

        assertThat(name.name()).isEqualTo("카스 프레시");
        assertThat(name.product()).isEqualTo("프레시");
        assertThat(name.spellings()).contains("카스 프레시").doesNotContain("오비맥주");
    }

    @Test
    void brandReadFromTheLabelCannotBeLeftOut() {
        assertThat(read("오비맥주", "카스", "프레시", null, null).isProductEnough()).isFalse();
        assertThat(read("오비맥주", "카스", "카스 프레시", null, null).isProductEnough()).isTrue();
        assertThat(read("오비맥주", null, "카스 프레시", null, null).isProductEnough()).isTrue();
        assertThat(read("오비맥주", "카스", null, null, null).isProductEnough()).isTrue();
    }

    @Test
    void companyAloneIsNotAName() {
        assertThat(read("오비맥주", "한맥", null, null, null).spellings()).doesNotContain("오비맥주");
        assertThat(read("오비맥주", null, "맥주", null, null).spellings()).doesNotContain("오비맥주");
        // 생산자만 읽었으면 그것이 이름일 수 있다.
        assertThat(read("닷사이", null, null, null, null).spellings()).containsExactly("닷사이");
    }

    @Test
    void repeatedMakerIsWrittenOnce() {
        assertThat(read("핸드앤몰트", null, "핸드앤몰트 슬로우 IPA", null, null).name()).isEqualTo("핸드앤몰트 슬로우 IPA");
        assertThat(read(null, "카스 프레시", "프레시", null, null).name()).isEqualTo("카스 프레시");
        // 짧은 이름이 다른 단어 속에 있는 것은 되풀이가 아니다.
        assertThat(read("라", null, "제를라 브루넬로", null, null).name()).isEqualTo("라 제를라 브루넬로");
    }

    @Test
    void ageFollowsTheBrandAndVintageComesLast() {
        assertThat(read(null, "맥캘란", "더블 캐스크", "12", null).spellings()).contains("맥캘란 12년 더블 캐스크");
        assertThat(read(null, "맥캘란", "12년산 더블 캐스크", "12 years", null).name()).isEqualTo("맥캘란 12년 더블 캐스크");
        assertThat(read("샤또 보네", null, "블랑", null, "2015").name()).isEqualTo("샤또 보네 블랑 2015");
        assertThat(read("샤또 보네", null, "블랑 2015년산", null, "2015").name()).isEqualTo("샤또 보네 블랑 2015");
    }

    @Test
    void kindAndVolumeAfterTheNameAreIgnored() {
        assertThat(read(null, "발렌타인", "17년 블렌디드 스카치 위스키", "17", null).name()).isEqualTo("발렌타인 17년");
        assertThat(read(null, "아사히", "수퍼 드라이 생맥주 캔 500ml", null, null).name()).isEqualTo("아사히 수퍼 드라이");
        assertThat(read("브룩라디", null, "싱글 몰트 위스키", null, "1984").name()).isEqualTo("브룩라디 1984");
        // 주종까지가 이름인 상품도 있으므로 떼지 않은 것과도 견준다.
        assertThat(read(null, "하이트", "흑맥주", null, null).name()).isEqualTo("하이트 흑맥주");
        assertThat(read(null, "산토리", "위스키", null, null).spellings()).contains("산토리", "산토리 위스키");
    }

    @Test
    void labelsWithoutKoreanAreNotCompared() {
        assertThat(KoreanLabelName.of(label("Macallan", null, "12 Double Cask", "12", null))).isEmpty();
        assertThat(KoreanLabelName.of(label(null, "獺祭", null, null, null))).isEmpty();
        assertThat(KoreanLabelName.of(label(null, null, null, null, null))).isEmpty();
        assertThat(read("The Macallan", "맥캘란", "-", null, null).name()).isEqualTo("맥캘란");
    }

    private static KoreanLabelName read(String producer, String brand, String expression, String age, String vintage) {
        return KoreanLabelName.of(label(producer, brand, expression, age, vintage)).orElseThrow();
    }

    private static LookupModels.LabelExtraction label(
            String producer, String brand, String expression, String age, String vintage
    ) {
        return new LookupModels.LabelExtraction(producer, brand, expression, age, null, null, vintage, null, null, 0.9);
    }
}
