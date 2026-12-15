package app.bottleuniverse.dogam;

import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/**
 * 지구본 도감 89개국(ISO 3166-1 numeric 3자리) 및 별칭 레지스트리.
 * {@code Bottle_Universe_BE/bottleuniverse/dogam/countries.py}와 100% 동일하다.
 */
public final class CountryRegistry {

    public record Country(String iso, String code, String nameKo, String nameEn) {
    }

    private static final List<Country> ALL = List.of(
            new Country("020", "AD", "안도라", "Andorra"),
            new Country("032", "AR", "아르헨티나", "Argentina"),
            new Country("036", "AU", "호주", "Australia"),
            new Country("040", "AT", "오스트리아", "Austria"),
            new Country("044", "BS", "바하마", "Bahamas"),
            new Country("051", "AM", "아르메니아", "Armenia"),
            new Country("052", "BB", "바베이도스", "Barbados"),
            new Country("056", "BE", "벨기에", "Belgium"),
            new Country("060", "BM", "버뮤다", "Bermuda"),
            new Country("070", "BA", "보스니아헤르체고비나", "Bosnia and Herzegovina"),
            new Country("076", "BR", "브라질", "Brazil"),
            new Country("100", "BG", "불가리아", "Bulgaria"),
            new Country("116", "KH", "캄보디아", "Cambodia"),
            new Country("124", "CA", "캐나다", "Canada"),
            new Country("144", "LK", "스리랑카", "Sri Lanka"),
            new Country("152", "CL", "칠레", "Chile"),
            new Country("156", "CN", "중국", "China"),
            new Country("158", "TW", "대만", "Taiwan"),
            new Country("170", "CO", "콜롬비아", "Colombia"),
            new Country("188", "CR", "코스타리카", "Costa Rica"),
            new Country("191", "HR", "크로아티아", "Croatia"),
            new Country("196", "CY", "키프로스", "Cyprus"),
            new Country("203", "CZ", "체코", "Czechia"),
            new Country("208", "DK", "덴마크", "Denmark"),
            new Country("214", "DO", "도미니카공화국", "Dominican Republic"),
            new Country("233", "EE", "에스토니아", "Estonia"),
            new Country("234", "FO", "페로 제도", "Faroe Islands"),
            new Country("246", "FI", "핀란드", "Finland"),
            new Country("250", "FR", "프랑스", "France"),
            new Country("268", "GE", "조지아", "Georgia"),
            new Country("275", "PS", "팔레스타인", "Palestine"),
            new Country("276", "DE", "독일", "Germany"),
            new Country("300", "GR", "그리스", "Greece"),
            new Country("320", "GT", "과테말라", "Guatemala"),
            new Country("344", "HK", "홍콩", "Hong Kong"),
            new Country("348", "HU", "헝가리", "Hungary"),
            new Country("352", "IS", "아이슬란드", "Iceland"),
            new Country("356", "IN", "인도", "India"),
            new Country("360", "ID", "인도네시아", "Indonesia"),
            new Country("372", "IE", "아일랜드", "Ireland"),
            new Country("376", "IL", "이스라엘", "Israel"),
            new Country("380", "IT", "이탈리아", "Italy"),
            new Country("388", "JM", "자메이카", "Jamaica"),
            new Country("392", "JP", "일본", "Japan"),
            new Country("404", "KE", "케냐", "Kenya"),
            new Country("410", "KR", "대한민국", "South Korea"),
            new Country("418", "LA", "라오스", "Laos"),
            new Country("422", "LB", "레바논", "Lebanon"),
            new Country("428", "LV", "라트비아", "Latvia"),
            new Country("440", "LT", "리투아니아", "Lithuania"),
            new Country("442", "LU", "룩셈부르크", "Luxembourg"),
            new Country("470", "MT", "몰타", "Malta"),
            new Country("484", "MX", "멕시코", "Mexico"),
            new Country("498", "MD", "몰도바", "Moldova"),
            new Country("504", "MA", "모로코", "Morocco"),
            new Country("528", "NL", "네덜란드", "Netherlands"),
            new Country("554", "NZ", "뉴질랜드", "New Zealand"),
            new Country("578", "NO", "노르웨이", "Norway"),
            new Country("586", "PK", "파키스탄", "Pakistan"),
            new Country("591", "PA", "파나마", "Panama"),
            new Country("604", "PE", "페루", "Peru"),
            new Country("608", "PH", "필리핀", "Philippines"),
            new Country("616", "PL", "폴란드", "Poland"),
            new Country("620", "PT", "포르투갈", "Portugal"),
            new Country("630", "PR", "푸에르토리코", "Puerto Rico"),
            new Country("642", "RO", "루마니아", "Romania"),
            new Country("643", "RU", "러시아", "Russia"),
            new Country("688", "RS", "세르비아", "Serbia"),
            new Country("702", "SG", "싱가포르", "Singapore"),
            new Country("703", "SK", "슬로바키아", "Slovakia"),
            new Country("704", "VN", "베트남", "Vietnam"),
            new Country("705", "SI", "슬로베니아", "Slovenia"),
            new Country("710", "ZA", "남아프리카공화국", "South Africa"),
            new Country("716", "ZW", "짐바브웨", "Zimbabwe"),
            new Country("724", "ES", "스페인", "Spain"),
            new Country("752", "SE", "스웨덴", "Sweden"),
            new Country("756", "CH", "스위스", "Switzerland"),
            new Country("764", "TH", "태국", "Thailand"),
            new Country("780", "TT", "트리니다드 토바고", "Trinidad and Tobago"),
            new Country("792", "TR", "튀르키예", "Türkiye"),
            new Country("804", "UA", "우크라이나", "Ukraine"),
            new Country("807", "MK", "북마케도니아", "North Macedonia"),
            new Country("818", "EG", "이집트", "Egypt"),
            new Country("826", "GB", "영국", "United Kingdom"),
            new Country("840", "US", "미국", "United States"),
            new Country("850", "VI", "미국령 버진아일랜드", "U.S. Virgin Islands"),
            new Country("858", "UY", "우루과이", "Uruguay"),
            new Country("860", "UZ", "우즈베키스탄", "Uzbekistan"),
            new Country("862", "VE", "베네수엘라", "Venezuela")
    );

    private static final Map<String, Country> BY_ISO;
    private static final Map<String, String> BY_RAW;

    static {
        Map<String, Country> isoMap = new HashMap<>();
        Map<String, String> rawMap = new HashMap<>();
        for (Country c : ALL) {
            isoMap.put(c.iso(), c);
            rawMap.put(c.nameKo(), c.iso());
            rawMap.put(c.code(), c.iso());
        }
        rawMap.put("스코틀랜드", "826");
        rawMap.put("잉글랜드", "826");
        rawMap.put("웨일스", "826");
        rawMap.put("북아일랜드", "826");
        BY_ISO = Map.copyOf(isoMap);
        BY_RAW = Map.copyOf(rawMap);
    }

    private CountryRegistry() {
    }

    public static List<Country> all() {
        return ALL;
    }

    public static Optional<Country> findByIso(String iso) {
        if (iso == null) {
            return Optional.empty();
        }
        return Optional.ofNullable(BY_ISO.get(iso));
    }

    public static String isoFor(String rawCountry) {
        if (rawCountry == null) {
            return null;
        }
        String value = stripUnicodeWhitespace(rawCountry);
        if (value.isEmpty()) {
            return null;
        }
        String direct = BY_RAW.get(value);
        if (direct != null) {
            return direct;
        }
        return BY_RAW.get(value.toUpperCase(Locale.ROOT));
    }

    private static String stripUnicodeWhitespace(String s) {
        int start = 0;
        int end = s.length();
        while (start < end && isUnicodeSpace(s.charAt(start))) {
            start++;
        }
        while (end > start && isUnicodeSpace(s.charAt(end - 1))) {
            end--;
        }
        return s.substring(start, end);
    }

    private static boolean isUnicodeSpace(char c) {
        return Character.isWhitespace(c) || Character.isSpaceChar(c);
    }
}
