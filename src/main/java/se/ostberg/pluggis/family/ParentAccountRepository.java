package se.ostberg.pluggis.family;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;

public interface ParentAccountRepository extends JpaRepository<ParentAccount, Long> {

    Optional<ParentAccount> findByEmailIgnoreCase(String email);

    Optional<ParentAccount> findByTokenHash(String tokenHash);

    List<ParentAccount> findByFamilyId(Long familyId);
}
