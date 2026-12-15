package app.bottleuniverse.auth.repository;

import app.bottleuniverse.auth.entity.SocialAccount;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Optional;

public interface SocialAccountRepository extends JpaRepository<SocialAccount, String> {

    Optional<SocialAccount> findByProviderAndProviderSubject(String provider, String providerSubject);
}
