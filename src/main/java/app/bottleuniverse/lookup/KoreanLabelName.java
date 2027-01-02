package app.bottleuniverse.lookup;

import app.bottleuniverse.catalog.ProductNameSearch;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * 한글이 적힌 라벨에서 읽은 이름. 상품의 한글 이름과 비교할 때 쓴다.
 *
 * <p>라벨은 생산자·상표·이름이 나뉘어 오고, 한글 라벨의 생산자는 상품 이름에 없는 제조사나 수입사일 때가 많다.
 * (예: 오비맥주 / 카스 / 프레시 → 카스 프레시)</p>
 *
 * @param name      상표와 이름, 숙성 연수와 빈티지를 이은 것
 * @param product   그중 상품을 가장 잘 가리키는 부분. 회사만 같은 상품을 거르는 데 쓴다
 * @param spellings 상품의 이름 전체와 같으면 그 상품으로 볼 수 있는 표기
 * @param isProductEnough {@code product}만 같아도 그 상품으로 볼지. 상표를 따로 읽었으면 상표까지 같아야 한다.
 *                        (카스 / 프레시는 이름이 "프레시"인 상품이 아니다)
 */
record KoreanLabelName(String name, String product, List<String> spellings, boolean isProductEnough) {

    private static final Pattern HANGUL = Pattern.compile("[가-힣]");
    /** 상품 이름에는 빈티지를 숫자로만 적는다. (2015년산 → 2015) */
    private static final Pattern YEAR = Pattern.compile("(?<![0-9])((?:19|20)[0-9]{2})년산?");
    /** 이름 뒤에 붙는 주종과 용량. 상품 이름에는 대개 없다. */
    private static final Pattern KIND = Pattern.compile("""
            (?x) (?: (?<=\\s | ^) (?:
                (?: (?: 레드 | 화이트 | 로제 | 스파클링 ) \\s )? 와인
              | (?: (?: 싱글 | 블렌디드 ) \\s )? (?: 몰트 \\s )? (?: 스카치 \\s | 버번 \\s )? 위스키
              | [생병캔]? 맥주 | 사케 | 청주 | 캔 | 병
              | [0-9]+ \\s? (?: ml | mL | ML | 밀리리터 )
            ) \\s* )+ $""");

    static Optional<KoreanLabelName> of(LookupModels.LabelExtraction ex) {
        String producer = clean(ex.producer());
        String brand = clean(ex.brand());
        String expression = clean(ex.expression());
        if (Stream.of(producer, brand, expression).noneMatch(KoreanLabelName::hasHangul)) {
            return Optional.empty();
        }
        Integer age = TextNormalizer.normAge(ex.age());
        Integer vintage = TextNormalizer.normAge(ex.vintage());
        Set<String> spellings = new LinkedHashSet<>();
        addSpellings(spellings, producer, withoutKind(brand), withoutKind(expression), age, vintage);
        addSpellings(spellings, producer, brand, expression, age, vintage);
        if (!brand.isEmpty() || !expression.isEmpty()) {
            // 회사만 같은 것은 같은 상품이 아니다. (오비맥주 / 한맥은 "오비 맥주"라고도 하는 OB 라거가 아니다)
            spellings.remove(producer);
        }

        String product = product(producer, withoutKind(brand), withoutKind(expression));
        String name = join(maker(producer, withoutKind(brand)), product);
        return Optional.of(new KoreanLabelName(
                withNumber(withNumber(name, age, ""), vintage, ""), product, List.copyOf(spellings),
                withoutKind(brand).isEmpty() || name.equals(product)));
    }

    private static void addSpellings(
            Set<String> spellings, String producer, String brand, String expression, Integer age, Integer vintage
    ) {
        String product = product(producer, brand, expression);
        String maker = maker(producer, brand);
        String name = join(maker, product);
        for (String spelling : List.of(name, product, join(producer, product), join(producer, name))) {
            spellings.add(withNumber(withNumber(spelling, age, "년"), vintage, ""));
        }
        // 한글 이름은 숙성 연수를 상표 바로 뒤에 적는다. (맥캘란 12년 더블 캐스크)
        if (age != null && !maker.isEmpty() && name.equals(maker + " " + product)) {
            spellings.add(withNumber(withNumber(maker, age, "년") + " " + product, vintage, ""));
        }
    }

    /** 원어로 적힌 생산자는 점수를 매길 때 이미 비교하므로 한글 이름에 붙이지 않는다. */
    private static String maker(String producer, String brand) {
        return !brand.isEmpty() ? brand : hasHangul(producer) ? producer : "";
    }

    private static String product(String producer, String brand, String expression) {
        return !expression.isEmpty() ? expression : !brand.isEmpty() ? brand : producer;
    }

    private static String clean(String part) {
        String text = Objects.requireNonNullElse(part, "");
        if (ProductNameSearch.letters(text).isEmpty()) {
            return "";
        }
        return YEAR.matcher(text).replaceAll("$1").replace("년산", "년").strip();
    }

    private static String withoutKind(String part) {
        return KIND.matcher(part).replaceFirst("").strip();
    }

    /** 한쪽이 다른 쪽을 이미 담고 있으면 겹쳐 적지 않는다. */
    private static String join(String maker, String product) {
        String makerLetters = ProductNameSearch.letters(maker);
        String productLetters = ProductNameSearch.letters(product);
        if (productLetters.startsWith(makerLetters)) {
            return product;
        }
        return makerLetters.endsWith(productLetters) ? maker : maker + " " + product;
    }

    private static String withNumber(String text, Integer number, String unit) {
        if (number == null || Pattern.compile("(?<![0-9])" + number + "(?![0-9])").matcher(text).find()) {
            return text;
        }
        return text + " " + number + unit;
    }

    private static boolean hasHangul(String text) {
        return HANGUL.matcher(text).find();
    }
}
