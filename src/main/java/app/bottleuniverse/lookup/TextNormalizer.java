package app.bottleuniverse.lookup;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * {@code Bottle_Universe_BE/bottleuniverse/normalize.py}의 1:1 이식.
 * 전 스크립트(한글·한자·가나·라틴)를 유지하고 전각 공백(U+3000)·NBSP(U+00A0)를 포함한
 * 모든 유니코드 공백을 Python {@code re.sub(r"\s+", " ", ..., UNICODE)} 및 {@code str.split()}과 동일하게 정규화한다.
 */
public final class TextNormalizer {

    private static final Pattern NON_WORD_SPACE = Pattern.compile("[^\\p{L}\\p{N}_\\s]", Pattern.UNICODE_CHARACTER_CLASS);
    private static final Pattern UNICODE_SPACE = Pattern.compile("[\\s\\p{Zs}]+", Pattern.UNICODE_CHARACTER_CLASS);
    private static final Pattern FIRST_DIGITS = Pattern.compile("\\d+");

    public static final Map<String, String> TOKEN_ALIAS = Map.ofEntries(
            Map.entry("맥캘란", "macallan"),
            Map.entry("글렌피딕", "glenfiddich"),
            Map.entry("라프로익", "laphroaig"),
            Map.entry("발베니", "balvenie"),
            Map.entry("글렌리벳", "glenlivet"),
            Map.entry("글렌리벴", "glenlivet"),
            Map.entry("라가불린", "lagavulin"),
            Map.entry("아드벡", "ardbeg"),
            Map.entry("하이랜드파크", "highland park"),
            Map.entry("셰리", "sherry"),
            Map.entry("버번", "bourbon"),
            Map.entry("피트", "peat"),
            Map.entry("glenfidich", "glenfiddich")
    );

    public static final Set<String> NOISE_TOKENS = Set.of(
            "single", "malt", "scotch", "whisky", "whiskey", "the", "of", "aged",
            "years", "year", "old", "yo", "distillery", "reserve", "limited",
            "edition", "cask", "strength", "bottled", "highland", "speyside"
    );

    private TextNormalizer() {
    }

    public static String normText(String s) {
        if (s == null || s.isEmpty()) {
            return "";
        }
        String lower = s.toLowerCase(Locale.ROOT);
        String cleaned = NON_WORD_SPACE.matcher(lower).replaceAll(" ");
        cleaned = UNICODE_SPACE.matcher(cleaned).replaceAll(" ").strip();
        if (cleaned.isEmpty()) {
            return "";
        }
        String[] parts = UNICODE_SPACE.split(cleaned);
        StringBuilder sb = new StringBuilder(cleaned.length());
        for (int i = 0; i < parts.length; i++) {
            if (parts[i].isEmpty()) {
                continue;
            }
            if (!sb.isEmpty()) {
                sb.append(' ');
            }
            sb.append(TOKEN_ALIAS.getOrDefault(parts[i], parts[i]));
        }
        return sb.toString();
    }

    public static Integer normAge(Object v) {
        if (v == null) {
            return null;
        }
        String str = String.valueOf(v);
        if (str.isEmpty()) {
            return null;
        }
        Matcher m = FIRST_DIGITS.matcher(str);
        if (!m.find()) {
            return null;
        }
        try {
            return Integer.parseInt(m.group());
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    public static List<String> tokens(String s) {
        String normalized = normText(s);
        if (normalized.isEmpty()) {
            return List.of();
        }
        String[] parts = UNICODE_SPACE.split(normalized);
        List<String> out = new ArrayList<>(parts.length);
        for (String t : parts) {
            if (!t.isEmpty() && !NOISE_TOKENS.contains(t)) {
                out.add(t);
            }
        }
        return out;
    }
}
