package se.ostberg.pluggis.stats;

import org.springframework.data.jpa.repository.JpaRepository;

import java.time.LocalDate;
import java.util.List;

public interface ReviewLogRepository extends JpaRepository<ReviewLog, Long> {

    List<ReviewLog> findByDeviceIdAndReviewedOnGreaterThanEqual(String deviceId, LocalDate from);

    @org.springframework.data.jpa.repository.Modifying
    @org.springframework.data.jpa.repository.Query("delete from ReviewLog r where r.homeworkId = :homeworkId")
    int deleteByHomework(@org.springframework.data.repository.query.Param("homeworkId") Long homeworkId);

    List<ReviewLog> findByHomeworkIdAndReviewedOnGreaterThanEqual(Long homeworkId, LocalDate from);

    /** Antal svar och rätt per läxa och källa (äldre svar utan läxa grupperas per kortlek). */
    @org.springframework.data.jpa.repository.Query("select r.homeworkId, r.deckId, r.source, count(r), "
            + "sum(case when r.correct = true then 1 else 0 end), max(r.reviewedAt) "
            + "from ReviewLog r where r.deviceId = :deviceId group by r.homeworkId, r.deckId, r.source")
    List<Object[]> perHomework(@org.springframework.data.repository.query.Param("deviceId") String deviceId);
}
