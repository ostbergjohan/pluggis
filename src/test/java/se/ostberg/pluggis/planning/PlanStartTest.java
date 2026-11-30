package se.ostberg.pluggis.planning;

import org.junit.jupiter.api.Test;

import java.time.DayOfWeek;
import java.time.LocalDate;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class PlanStartTest {

    private static final Set<DayOfWeek> WEEKDAYS = EnumSet.range(DayOfWeek.MONDAY, DayOfWeek.FRIDAY);
    private static final Set<DayOfWeek> ALL = EnumSet.allOf(DayOfWeek.class);
    private final LocalDate today = LocalDate.of(2026, 11, 30);   // måndag

    @Test
    void sizeFollowsWeight() {
        assertThat(PlanStart.size(20)).isEqualTo(PlanStart.Size.SMALL);
        assertThat(PlanStart.size(50)).isEqualTo(PlanStart.Size.NORMAL);
        assertThat(PlanStart.size(90)).isEqualTo(PlanStart.Size.BIG);
    }

    @Test
    void neededMinutesAndDays() {
        // vanligt prov, 60 min läsning: 60 + 30 + 20 = 110 min → 5 dagar + buffert
        assertThat(PlanStart.neededMinutes(60, 50)).isEqualTo(110);
        assertThat(PlanStart.neededDays(110)).isEqualTo(6);
        // stort prov, 130 min läsning, vikt 90: (130 + 65 + 40) × 1,4 = 329
        assertThat(PlanStart.neededMinutes(130, 90)).isEqualTo(329);
        // inget material än: standardlästid
        assertThat(PlanStart.neededMinutes(0, 50)).isEqualTo(PlanStart.neededMinutes(60, 50));
    }

    @Test
    void startsEarlyEnoughButNotTooEarly() {
        LocalDate due = LocalDate.of(2026, 12, 18);   // fredag om knappt tre veckor
        // 6 pluggdagar alla dagar: 12–17 dec, inom 4–10 dagar före
        assertThat(PlanStart.start(today, due, ALL, 6, 4, 10)).isEqualTo(LocalDate.of(2026, 12, 12));
        // bara vardagar: 6 vardagar bakåt från 17 dec = 10 dec (8 dagar före)
        assertThat(PlanStart.start(today, due, WEEKDAYS, 6, 4, 10)).isEqualTo(LocalDate.of(2026, 12, 10));
        // behöver många dagar: stoppas vid tidigast (10 dagar före = 8 dec)
        assertThat(PlanStart.start(today, due, ALL, 30, 4, 10)).isEqualTo(LocalDate.of(2026, 12, 8));
        // behöver bara en dag: ändå senast 4 dagar före
        assertThat(PlanStart.start(today, due, ALL, 1, 4, 10)).isEqualTo(LocalDate.of(2026, 12, 14));
    }

    @Test
    void neverBeforeToday() {
        LocalDate due = today.plusDays(3);
        assertThat(PlanStart.start(today, due, ALL, 6, 4, 10)).isEqualTo(today);
    }

    @Test
    void leadIsParsedAndCleanedUp() {
        assertThat(PlanStart.Lead.parse(null)).isEqualTo(PlanStart.Lead.defaults());
        assertThat(PlanStart.Lead.parse("trasigt")).isEqualTo(PlanStart.Lead.defaults());
        PlanStart.Lead l = PlanStart.Lead.of(List.of(3, 2, 4, 12, 99, 7));   // fel ordning och för stort
        assertThat(l).isEqualTo(new PlanStart.Lead(2, 3, 4, 12, 7, 42));
        assertThat(PlanStart.Lead.parse(l.format())).isEqualTo(l);
        assertThat(PlanStart.Lead.defaults().max(PlanStart.Size.BIG)).isEqualTo(11);
        assertThatThrownBy(() -> PlanStart.Lead.of(List.of(1, 2))).isInstanceOf(IllegalArgumentException.class);
    }
}
