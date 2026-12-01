package se.ostberg.pluggis.planning;

import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class CrunchTopUpTest {

    private static final LocalDate D1 = LocalDate.of(2026, 12, 1), D2 = D1.plusDays(1);

    @Test
    void fillsUpToTheNeedWithinTheCrunchCap() {
        // Claude höll sig till 60 min/dag, men provet behöver ca 200 min: fylls på upp till 120 min/dag
        var drafts = List.of(new PlanDays.Draft(D1, "Läs s. 40–50", 30, PlanItem.Type.READ),
                new PlanDays.Draft(D1, "Läs s. 51–60", 30, PlanItem.Type.READ),
                new PlanDays.Draft(D2, "Övningspass: begrepp", 25, PlanItem.Type.PRACTICE),
                new PlanDays.Draft(D2, "Testprov i Pluggis", 20, PlanItem.Type.REVIEW));
        var out = PlanningService.topUp("Prov Ljus", drafts, List.of(D1, D2), 200, d -> 120, Map.of());
        int total = out.stream().mapToInt(PlanDays.Draft::minutes).sum();
        assertThat(total).isGreaterThanOrEqualTo(190);
        for (LocalDate d : List.of(D1, D2)) {
            assertThat(out.stream().filter(x -> x.date().equals(d)).mapToInt(PlanDays.Draft::minutes).sum()).isLessThanOrEqualTo(120);
        }
        assertThat(out).filteredOn(x -> x.task().contains("Testprov")).hasSize(1);   // inget extra testprov
    }

    @Test
    void nothingAddedWhenThePlanIsEnough() {
        var drafts = List.of(new PlanDays.Draft(D1, "Läs", 30, PlanItem.Type.READ));
        assertThat(PlanningService.topUp("X", drafts, List.of(D1), 35, d -> 120, Map.of())).hasSize(1);
    }
}
