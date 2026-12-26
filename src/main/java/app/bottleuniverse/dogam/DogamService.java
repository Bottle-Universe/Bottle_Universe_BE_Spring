package app.bottleuniverse.dogam;

import app.bottleuniverse.auth.security.AuthenticatedUser;
import app.bottleuniverse.catalog.ProductImageProxyService;
import app.bottleuniverse.common.cursor.CursorCodec;
import app.bottleuniverse.common.error.ApiException;
import app.bottleuniverse.common.error.ErrorCode;
import app.bottleuniverse.common.error.ErrorResponse;
import org.springframework.stereotype.Service;

import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

@Service
public class DogamService {

    private static final Set<String> VALID_CATEGORIES = Set.of("위스키", "와인", "맥주", "사케");
    private static final Map<String, DogamRepository.NameLanguage> NAME_LANGUAGES = Map.of(
            "ko", DogamRepository.NameLanguage.KO,
            "en", DogamRepository.NameLanguage.EN
    );

    private final DogamRepository dogamRepository;
    private final CursorCodec cursorCodec;
    private final ProductImageProxyService imageProxyService;

    public DogamService(
            DogamRepository dogamRepository,
            CursorCodec cursorCodec,
            ProductImageProxyService imageProxyService
    ) {
        this.dogamRepository = dogamRepository;
        this.cursorCodec = cursorCodec;
        this.imageProxyService = imageProxyService;
    }

    public DogamDtos.DogamCountriesOut listCountries(AuthenticatedUser user) {
        List<DogamDtos.CountryOut> stats = buildCountryStats(user);
        long productTotal = stats.stream().mapToLong(DogamDtos.CountryOut::total).sum();
        Long tastedCountryCount = user == null
                ? null
                : stats.stream().filter(c -> c.tasted() != null && c.tasted() > 0).count();
        return new DogamDtos.DogamCountriesOut(stats.size(), productTotal, tastedCountryCount, stats);
    }

    public DogamDtos.DogamProductPageOut listCountryProducts(
            String iso,
            String category,
            String q,
            boolean tastedOnly,
            int limit,
            String cursor,
            String lang,
            AuthenticatedUser user
    ) {
        if (category != null && !VALID_CATEGORIES.contains(category)) {
            throw invalidLiteral("category");
        }
        if (lang != null && !NAME_LANGUAGES.containsKey(lang)) {
            throw invalidLiteral("lang");
        }

        DogamDtos.CountryOut countryStat = buildCountryStats(user).stream()
                .filter(c -> c.iso().equals(iso))
                .findFirst()
                .orElseGet(() -> loadFreshCountryStat(iso, user)
                        .orElseThrow(() -> new ApiException(ErrorCode.COUNTRY_NOT_FOUND)));

        if (tastedOnly && user == null) {
            throw new ApiException(ErrorCode.MISSING_ACCESS_TOKEN);
        }

        String escapedPattern = escapeIlikePattern(q);
        String userId = user != null ? user.id() : null;
        boolean hasCursor = cursor != null && !cursor.isBlank();
        List<DogamRepository.DogamProductRow> rows;
        if (lang == null) {
            CursorCodec.DogamCursor after = hasCursor ? cursorCodec.decodeDogam(cursor) : null;
            rows = dogamRepository.findCountryProducts(
                    iso, category, escapedPattern, userId, tastedOnly,
                    after != null ? after.name() : null,
                    after != null ? after.productId() : null,
                    limit + 1
            );
        } else {
            DogamRepository.NameLanguage language = NAME_LANGUAGES.get(lang);
            rows = dogamRepository.findCountryProductsByName(
                    iso, category, escapedPattern, userId, tastedOnly,
                    language,
                    hasCursor ? cursorCodec.decodeDogamName(cursor, lang, language.unnamedGroup()) : null,
                    limit + 1
            );
        }

        String nextCursor = null;
        if (rows.size() > limit) {
            rows = rows.subList(0, limit);
            DogamRepository.DogamProductRow last = rows.get(rows.size() - 1);
            nextCursor = lang == null
                    ? cursorCodec.encodeDogam(last.name(), last.id())
                    : cursorCodec.encodeDogamName(lang, NAME_LANGUAGES.get(lang).cursorAfter(last));
        }

        List<DogamDtos.DogamItemOut> items = rows.stream()
                .map(row -> new DogamDtos.DogamItemOut(
                        new DogamDtos.DogamProductOut(
                                row.id(),
                                row.name(),
                                row.nameKo(),
                                row.nameEn(),
                                row.brand(),
                                row.category(),
                                row.region(),
                                row.abv(),
                                row.imageUrl(),
                                imageProxyService.proxyPath(row.id(), row.imageUrl())
                        ),
                        user == null ? null : Boolean.TRUE.equals(row.isFavorite()),
                        user == null ? null : row.tastedAt()
                ))
                .toList();

        return new DogamDtos.DogamProductPageOut(countryStat, items, nextCursor);
    }

    private static ApiException invalidLiteral(String parameter) {
        return new ApiException(ErrorCode.VALIDATION_ERROR, List.of(
                new ErrorResponse.ErrorField(List.of("query", parameter), "literal_error")
        ));
    }

    private List<DogamDtos.CountryOut> buildCountryStats(AuthenticatedUser user) {
        Map<String, CountryAccumulator> accMap = new LinkedHashMap<>();
        for (DogamRepository.CountryCategoryCount row : dogamRepository.findCatalogCountryCounts()) {
            CountryRegistry.Country country = CountryRegistry.findByIso(row.iso()).orElse(null);
            if (country == null) {
                continue;
            }
            CountryAccumulator acc = accMap.computeIfAbsent(country.iso(), k -> new CountryAccumulator(country, user != null));
            acc.total += row.count();
            acc.categories.merge(row.category(), row.count(), Long::sum);
        }

        if (user != null) {
            for (DogamRepository.CountryCategoryCount row : dogamRepository.findUserTastedCounts(user.id())) {
                CountryAccumulator acc = accMap.get(row.iso());
                if (acc != null) {
                    acc.tasted += row.count();
                    acc.tastedCategories.merge(row.category(), row.count(), Long::sum);
                }
            }
        }

        return accMap.values().stream()
                .sorted(Comparator.comparingLong((CountryAccumulator a) -> -a.total)
                        .thenComparing(a -> a.country.iso()))
                .map(CountryAccumulator::toDto)
                .toList();
    }

    private java.util.Optional<DogamDtos.CountryOut> loadFreshCountryStat(String iso, AuthenticatedUser user) {
        CountryRegistry.Country country = CountryRegistry.findByIso(iso).orElse(null);
        if (country == null) {
            return java.util.Optional.empty();
        }
        List<DogamRepository.CountryCategoryCount> freshRows = dogamRepository.findCatalogCountryCountsForIso(iso);
        if (freshRows.isEmpty()) {
            return java.util.Optional.empty();
        }
        CountryAccumulator acc = new CountryAccumulator(country, user != null);
        for (DogamRepository.CountryCategoryCount row : freshRows) {
            acc.total += row.count();
            acc.categories.merge(row.category(), row.count(), Long::sum);
        }
        if (user != null) {
            for (DogamRepository.CountryCategoryCount row : dogamRepository.findUserTastedCounts(user.id())) {
                if (iso.equals(row.iso())) {
                    acc.tasted += row.count();
                    acc.tastedCategories.merge(row.category(), row.count(), Long::sum);
                }
            }
        }
        return java.util.Optional.of(acc.toDto());
    }

    static String escapeIlikePattern(String rawQuery) {
        if (rawQuery == null) {
            return null;
        }
        String trimmed = rawQuery.strip();
        if (trimmed.isEmpty()) {
            return null;
        }
        String escaped = trimmed
                .replace("\\", "\\\\")
                .replace("%", "\\%")
                .replace("_", "\\_");
        return "%" + escaped + "%";
    }

    private static final class CountryAccumulator {
        final CountryRegistry.Country country;
        final boolean authenticated;
        long total = 0L;
        final Map<String, Long> categories = new LinkedHashMap<>();
        long tasted = 0L;
        final Map<String, Long> tastedCategories = new LinkedHashMap<>();

        CountryAccumulator(CountryRegistry.Country country, boolean authenticated) {
            this.country = country;
            this.authenticated = authenticated;
        }

        DogamDtos.CountryOut toDto() {
            return new DogamDtos.CountryOut(
                    country.iso(),
                    country.code(),
                    country.nameKo(),
                    country.nameEn(),
                    total,
                    Collections.unmodifiableMap(new LinkedHashMap<>(categories)),
                    authenticated ? tasted : null,
                    authenticated ? Collections.unmodifiableMap(new LinkedHashMap<>(tastedCategories)) : null
            );
        }
    }
}
