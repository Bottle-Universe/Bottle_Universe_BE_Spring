package app.bottleuniverse.auth.repository;

import app.bottleuniverse.auth.entity.User;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Optional;

public interface UserRepository extends JpaRepository<User, String> {

    Optional<User> findByEmail(String email);

    boolean existsByNicknameKey(String nicknameKey);
}
