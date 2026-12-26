package app.bottleuniverse.dogam;

import app.bottleuniverse.auth.security.AuthenticatedUser;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.Size;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@Validated
@RestController
@RequestMapping("/v1/dogam")
public class DogamController {

    private final DogamService dogamService;

    public DogamController(DogamService dogamService) {
        this.dogamService = dogamService;
    }

    @GetMapping("/countries")
    public DogamDtos.DogamCountriesOut listCountries(@AuthenticationPrincipal AuthenticatedUser user) {
        return dogamService.listCountries(user);
    }

    @GetMapping("/countries/{iso}/products")
    public DogamDtos.DogamProductPageOut listCountryProducts(
            @PathVariable String iso,
            @RequestParam(required = false) String category,
            @RequestParam(required = false) @Size(max = 100) String q,
            @RequestParam(name = "tasted_only", defaultValue = "false") boolean tastedOnly,
            @RequestParam(defaultValue = "20") @Min(1) @Max(50) int limit,
            @RequestParam(required = false) @Size(max = 2048) String cursor,
            @RequestParam(required = false) String lang,
            @AuthenticationPrincipal AuthenticatedUser user
    ) {
        return dogamService.listCountryProducts(iso, category, q, tastedOnly, limit, cursor, lang, user);
    }
}
