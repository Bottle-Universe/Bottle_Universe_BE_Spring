package app.bottleuniverse.catalog;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.text.Normalizer;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

/**
 * 와인의 종류. 상품의 품종({@code products.variety})으로 정한다.
 *
 * <p>{@code catalog/wine-kinds.tsv}는 앱의 {@code src/data/wine.ts} 규칙으로 DB의 품종을 나눈 표다.
 * 이름까지 보는 앱의 답과 1.5%만 다르다(품종 칸에 피노 누아라고 적힌 로제나 샴페인).
 * 표에 없는 품종과 와인이 아닌 상품은 {@code null}이다.</p>
 */
public enum WineKind {
    RED, WHITE, ROSE, SPARK;

    private static final Map<String, WineKind> BY_VARIETY = load();

    public static WineKind of(String category, String variety) {
        return "와인".equals(category) && variety != null ? BY_VARIETY.get(key(variety)) : null;
    }

    private static String key(String variety) {
        return Normalizer.normalize(variety.strip(), Normalizer.Form.NFC).toLowerCase(Locale.ROOT);
    }

    private static Map<String, WineKind> load() {
        try (InputStream in = WineKind.class.getResourceAsStream("/catalog/wine-kinds.tsv")) {
            Map<String, WineKind> kinds = new HashMap<>();
            new String(in.readAllBytes(), StandardCharsets.UTF_8).lines().forEach(line -> {
                int tab = line.indexOf('\t');
                kinds.put(key(line.substring(tab + 1)), valueOf(line.substring(0, tab).toUpperCase(Locale.ROOT)));
            });
            return Map.copyOf(kinds);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
