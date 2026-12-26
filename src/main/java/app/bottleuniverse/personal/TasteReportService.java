package app.bottleuniverse.personal;

import app.bottleuniverse.catalog.ProductImageProxyService;
import app.bottleuniverse.dogam.CountryRegistry;
import app.bottleuniverse.flavor.FlavorAxes;
import app.bottleuniverse.recommend.RecommendEngine;
import app.bottleuniverse.recommend.TasteSpace;
import app.bottleuniverse.recommend.TasteSpaceCacheService;
import app.bottleuniverse.review.ReviewProperties;
import app.bottleuniverse.review.ReviewRepository;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * {@code GET /v1/users/me/taste-report} — 마셔 본 상품의 주종 상대 백분위 기반 취향 리포트.
 * 3개 이상 향미 상품이면 프로필 생성, 6개 이상이면 앞·뒤 절반 취향 변화 추세를 비교한다.
 */
@Service
public class TasteReportService {

    public static final int REPORT_MIN_PRODUCTS = 3;
    public static final int TREND_MIN_PRODUCTS = 6;
    public static final int TOP_AXES = 3;
    public static final int RECENT_LIMIT = 5;

    private final JdbcClient jdbcClient;
    private final TasteSpaceCacheService tasteSpaceCacheService;
    private final ReviewProperties reviewProperties;
    private final ProductImageProxyService imageProxyService;

    public TasteReportService(
            JdbcClient jdbcClient,
            TasteSpaceCacheService tasteSpaceCacheService,
            ReviewProperties reviewProperties,
            ProductImageProxyService imageProxyService
    ) {
        this.jdbcClient = jdbcClient;
        this.tasteSpaceCacheService = tasteSpaceCacheService;
        this.reviewProperties = reviewProperties;
        this.imageProxyService = imageProxyService;
    }

    public PersonalDtos.TasteReportOut getTasteReport(String userId) {
        List<TastedRow> rows = jdbcClient.sql("""
                SELECT up.tasted_at,
                       p.id, p.name, p.name_ko, p.name_en, p.brand, p.category, p.country, p.region, p.abv, p.image_url, p.is_active
                FROM user_products up
                JOIN products p ON p.id = up.product_id
                WHERE up.user_id = :userId AND up.tasted_at IS NOT NULL
                ORDER BY up.tasted_at ASC, up.product_id ASC
                """)
                .param("userId", userId)
                .query((rs, rowNum) -> {
                    String pid = rs.getString("id");
                    String img = rs.getString("image_url");
                    BigDecimal abv = rs.getBigDecimal("abv");
                    boolean active = rs.getBoolean("is_active");
                    PersonalDtos.PersonalProductOut product = new PersonalDtos.PersonalProductOut(
                            pid,
                            rs.getString("name"),
                            rs.getString("name_ko"),
                            rs.getString("name_en"),
                            nullToEmpty(rs.getString("brand")),
                            rs.getString("category"),
                            nullToEmpty(rs.getString("country")),
                            nullToEmpty(rs.getString("region")),
                            abv != null ? abv.doubleValue() : null,
                            img,
                            active ? imageProxyService.proxyPath(pid, img) : null,
                            active
                    );
                    return new TastedRow(rs.getObject("tasted_at", OffsetDateTime.class), product);
                })
                .list();

        List<FlavoredEntry> flavored = new ArrayList<>();
        if (!rows.isEmpty()) {
            TasteSpaceCacheService.TasteSpaceSnapshot snapshot =
                    tasteSpaceCacheService.getSnapshot(reviewProperties.getRecommendMinCategorySamples());
            for (TastedRow row : rows) {
                ReviewRepository.FlavorProfile profile = snapshot.byProductId().get(row.product().id());
                if (profile != null && !profile.averages().isEmpty()) {
                    flavored.add(new FlavoredEntry(profile.averages(), snapshot.space().positions(profile)));
                }
            }
        }

        boolean enough = flavored.size() >= REPORT_MIN_PRODUCTS;
        List<PersonalDtos.TasteAxisOut> axes = enough ? computeAxisStats(flavored) : List.of();
        List<PersonalDtos.TasteAxisOut> top = enough ? computeTopAxes(axes, flavored.size()) : List.of();
        String summaryText = !top.isEmpty()
                ? "마신 술들은 " + top.stream().map(PersonalDtos.TasteAxisOut::label).collect(Collectors.joining(", "))
                        + " 수준이 상대적으로 높아요"
                : null;

        List<String> earlierTop = List.of();
        List<String> recentTop = List.of();
        String trendText = null;
        if (flavored.size() >= TREND_MIN_PRODUCTS) {
            int mid = flavored.size() / 2;
            earlierTop = computeTopAxes(computeAxisStats(flavored.subList(0, mid)), mid).stream()
                    .map(PersonalDtos.TasteAxisOut::label)
                    .toList();
            recentTop = computeTopAxes(computeAxisStats(flavored.subList(mid, flavored.size())), flavored.size() - mid).stream()
                    .map(PersonalDtos.TasteAxisOut::label)
                    .toList();
            if (!earlierTop.isEmpty() && !recentTop.isEmpty()) {
                trendText = !earlierTop.get(0).equals(recentTop.get(0))
                        ? "최근에는 " + recentTop.get(0) + " 쪽으로 옮겨 가고 있어요 (이전: " + earlierTop.get(0) + ")"
                        : recentTop.get(0) + " 취향이 꾸준해요";
            }
        }

        Map<String, Long> categoryCounts = new LinkedHashMap<>();
        Map<CountryKey, Long> countryCounts = new LinkedHashMap<>();
        double abvSum = 0.0;
        int abvCount = 0;

        for (TastedRow row : rows) {
            PersonalDtos.PersonalProductOut product = row.product();
            categoryCounts.merge(product.category(), 1L, Long::sum);
            if (!product.country().isEmpty()) {
                String iso = CountryRegistry.isoFor(product.country());
                String displayName = iso != null
                        ? CountryRegistry.findByIso(iso).map(CountryRegistry.Country::nameKo).orElse(product.country())
                        : product.country();
                countryCounts.merge(new CountryKey(iso, displayName), 1L, Long::sum);
            }
            if (product.abv() != null) {
                abvSum += product.abv();
                abvCount++;
            }
        }

        List<PersonalDtos.CountOut> categories = categoryCounts.entrySet().stream()
                .sorted(Comparator.comparingLong((Map.Entry<String, Long> e) -> -e.getValue())
                        .thenComparing(Map.Entry::getKey))
                .map(e -> new PersonalDtos.CountOut(e.getKey(), e.getValue()))
                .toList();

        List<PersonalDtos.TasteCountryOut> countries = countryCounts.entrySet().stream()
                .sorted(Comparator.comparingLong((Map.Entry<CountryKey, Long> e) -> -e.getValue())
                        .thenComparing(e -> e.getKey().name()))
                .map(e -> new PersonalDtos.TasteCountryOut(e.getKey().iso(), e.getKey().name(), e.getValue()))
                .toList();

        Double averageAbv = abvCount > 0 ? RecommendEngine.roundHalfEven(abvSum / abvCount, 1) : null;

        List<PersonalDtos.TasteRecentOut> recent = new ArrayList<>();
        int start = Math.max(0, rows.size() - RECENT_LIMIT);
        for (int i = rows.size() - 1; i >= start; i--) {
            TastedRow row = rows.get(i);
            recent.add(new PersonalDtos.TasteRecentOut(row.product(), row.tastedAt()));
        }

        return new PersonalDtos.TasteReportOut(
                rows.size(),
                flavored.size(),
                enough,
                axes,
                top,
                summaryText,
                trendText,
                earlierTop,
                recentTop,
                categories,
                countries,
                averageAbv,
                recent
        );
    }

    private List<PersonalDtos.TasteAxisOut> computeAxisStats(List<FlavoredEntry> entries) {
        List<PersonalDtos.TasteAxisOut> stats = new ArrayList<>();
        for (String axis : FlavorAxes.AXES) {
            double rawSum = 0.0;
            double posSum = 0.0;
            int count = 0;
            for (FlavoredEntry entry : entries) {
                Double raw = entry.rawAverages().get(axis);
                if (raw != null) {
                    rawSum += raw;
                    posSum += entry.positions().get(axis);
                    count++;
                }
            }
            if (count == 0) {
                continue;
            }
            double avgPos = posSum / count;
            stats.add(new PersonalDtos.TasteAxisOut(
                    axis,
                    FlavorAxes.label(axis),
                    RecommendEngine.roundHalfEven(rawSum / count, 1),
                    RecommendEngine.roundHalfEven(avgPos, 2),
                    TasteSpace.level(avgPos),
                    count
            ));
        }
        return stats;
    }

    private List<PersonalDtos.TasteAxisOut> computeTopAxes(List<PersonalDtos.TasteAxisOut> stats, int productCount) {
        int floor = Math.max(1, (productCount + 1) / 2); // ceil(productCount / 2)
        return stats.stream()
                .filter(s -> !FlavorAxes.STRUCTURAL_AXES.contains(s.axis()) && s.productCount() >= floor)
                .sorted(Comparator.comparingDouble((PersonalDtos.TasteAxisOut s) -> -s.position())
                        .thenComparing(PersonalDtos.TasteAxisOut::axis))
                .limit(TOP_AXES)
                .toList();
    }

    private static String nullToEmpty(String s) {
        return s != null ? s : "";
    }

    private record TastedRow(OffsetDateTime tastedAt, PersonalDtos.PersonalProductOut product) {
    }

    private record FlavoredEntry(Map<String, Double> rawAverages, Map<String, Double> positions) {
    }

    private record CountryKey(String iso, String name) {
    }
}
