package app.bottleuniverse.catalog;

import org.junit.jupiter.api.Test;

import java.text.Normalizer;

import static org.assertj.core.api.Assertions.assertThat;

class WineKindTest {

    @Test
    void decidesKindFromVariety() {
        assertThat(WineKind.of("와인", "피노 누아")).isEqualTo(WineKind.RED);
        assertThat(WineKind.of("와인", "보르도 스타일 레드 블렌드")).isEqualTo(WineKind.RED);
        assertThat(WineKind.of("와인", "코르비나 블렌드")).isEqualTo(WineKind.RED);
        assertThat(WineKind.of("와인", "리슬링")).isEqualTo(WineKind.WHITE);
        assertThat(WineKind.of("와인", "믈롱")).isEqualTo(WineKind.WHITE);
        assertThat(WineKind.of("와인", "로제")).isEqualTo(WineKind.ROSE);
        assertThat(WineKind.of("와인", "샴페인 블렌드")).isEqualTo(WineKind.SPARK);
        assertThat(WineKind.of("와인", "글레라")).isEqualTo(WineKind.SPARK);
    }

    @Test
    void ignoresCaseSpacesAndUnicodeForm() {
        assertThat(WineKind.of("와인", " TOURIGA nacional ")).isEqualTo(WineKind.RED);
        assertThat(WineKind.of("와인", Normalizer.normalize("Mencía", Normalizer.Form.NFD))).isEqualTo(WineKind.RED);
        assertThat(WineKind.of("와인", Normalizer.normalize("피노 누아", Normalizer.Form.NFD))).isEqualTo(WineKind.RED);
    }

    @Test
    void isUnknownForOtherCategoriesAndUnlistedVarieties() {
        assertThat(WineKind.of("위스키", "피노 누아")).isNull();
        assertThat(WineKind.of("와인", "Other")).isNull();
        assertThat(WineKind.of("와인", null)).isNull();
        assertThat(WineKind.of(null, "피노 누아")).isNull();
    }
}
