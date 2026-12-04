package se.ostberg.pluggis.family;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;

public interface FamilyRepository extends JpaRepository<Family, Long> {

    Optional<Family> findFirstByOwnerTrue();

    List<Family> findAllByOrderByCreatedAtDesc();
}
