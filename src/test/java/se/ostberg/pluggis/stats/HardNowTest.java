package se.ostberg.pluggis.stats;

import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** "Svårt just nu": fel minst en gång och inte rätt de två senaste gångerna. */
class HardNowTest {

    private final Instant t0 = Instant.parse("2026-11-20T15:00:00Z");
    private final List<ReviewLog> logs = new ArrayList<>();
    private int minute;

    private void answer(String front, String back, boolean correct) {
        logs.add(new ReviewLog("fred", null, null, correct, LocalDate.of(2026, 11, 20), t0.plusSeconds(60L * minute++))
                .withText(front, back));
    }

    @Test
    void wrongAndNotYetLearnedIsHard() {
        answer("klorofyll", "det gröna färgämnet", false);
        answer("klorofyll", "det gröna färgämnet", true);   // bara en gång rätt efter felet – sitter inte än

        List<StatsService.Hard> hard = StatsService.hard(logs, 10);

        assertThat(hard).extracting(StatsService.Hard::front).containsExactly("klorofyll");
        assertThat(hard.get(0).wrong()).isEqualTo(1);
        assertThat(hard.get(0).right()).isEqualTo(1);
        assertThat(hard.get(0).back()).isEqualTo("det gröna färgämnet");
    }

    @Test
    void twoRightInARowMeansItSits() {
        answer("cellandning", "socker + syre ger energi", false);
        answer("cellandning", "socker + syre ger energi", false);
        answer("cellandning", "socker + syre ger energi", true);
        answer("cellandning", "socker + syre ger energi", true);

        assertThat(StatsService.hard(logs, 10)).isEmpty();
    }

    @Test
    void neverWrongIsNotHard() {
        answer("fotosyntes", "ljus + vatten + koldioxid", true);

        assertThat(StatsService.hard(logs, 10)).isEmpty();
    }

    @Test
    void lastAnswerWrongComesFirstThenMostWrong() {
        answer("A", "a", false);
        answer("A", "a", false);
        answer("A", "a", false);
        answer("A", "a", true);    // flest fel, men senaste svaret rätt
        answer("B", "b", false);   // senaste svaret fel
        answer("C", "c", false);
        answer("C", "c", false);   // senaste fel och fler fel än B

        assertThat(StatsService.hard(logs, 10)).extracting(StatsService.Hard::front).containsExactly("C", "B", "A");
        assertThat(StatsService.hard(logs, 2)).hasSize(2);
    }
}
