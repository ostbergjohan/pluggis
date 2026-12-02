package se.ostberg.pluggis.planning;

import java.time.DayOfWeek;
import java.time.LocalDate;
import java.util.List;
import java.util.Set;

/**
 * När pluggandet inför ett prov ska börja. Räknas i koden (inte av Claude) så att det blir samma varje gång:
 * hur mycket tid provet behöver → hur många pluggdagar → startdag, inom föräldrens gränser för provets storlek.
 *
 * <p>Bakgrund: att sprida ut pluggandet är bättre än att plugga allt på en gång, men för ett skolprov ger det lite
 * att börja mer än ett par veckor innan – och ett prov långt bort känns overkligt. Därför både ett tidigast och ett
 * senast.
 */
public final class PlanStart {

    private PlanStart() {
    }

    /** Provets storlek efter vikten: litet förhör (≤ 30 %), vanligt prov, stort prov (≥ 80 %). */
    public enum Size { SMALL, NORMAL, BIG }

    /** Ungefär så mycket plugg per dag och ämne (ett block, 15–25 min). */
    static final int MINUTES_PER_DAY = 25;

    /** Lästid när inget material med text finns än. */
    static final int DEFAULT_READING_MINUTES = 60;

    /**
     * Föräldrens gränser: börja tidigast {@code max} och senast {@code min} dagar före provet (kalenderdagar).
     * Sparas på eleven som sex tal: litet min/max, vanligt min/max, stort min/max.
     */
    public record Lead(int smallMin, int smallMax, int normalMin, int normalMax, int bigMin, int bigMax) {

        public static Lead defaults() {
            return new Lead(2, 4, 4, 10, 7, 11);
        }

        public int min(Size s) {
            return switch (s) {
                case SMALL -> smallMin;
                case NORMAL -> normalMin;
                case BIG -> bigMin;
            };
        }

        public int max(Size s) {
            return switch (s) {
                case SMALL -> smallMax;
                case NORMAL -> normalMax;
                case BIG -> bigMax;
            };
        }

        public List<Integer> toList() {
            return List.of(smallMin, smallMax, normalMin, normalMax, bigMin, bigMax);
        }

        /** Från listan i föräldravyn: rimliga gränser (1–42 dagar) och tidigast aldrig senare än senast. */
        public static Lead of(List<Integer> v) {
            if (v == null || v.size() != 6 || v.stream().anyMatch(java.util.Objects::isNull)) {
                throw new IllegalArgumentException("Ange tidigast och senast för litet förhör, vanligt prov och stort prov");
            }
            int[] a = v.stream().mapToInt(i -> Math.max(1, Math.min(42, i))).toArray();
            for (int i = 0; i < 6; i += 2) {
                if (a[i] > a[i + 1]) {
                    int t = a[i];
                    a[i] = a[i + 1];
                    a[i + 1] = t;
                }
            }
            return new Lead(a[0], a[1], a[2], a[3], a[4], a[5]);
        }

        public String format() {
            return String.join(",", toList().stream().map(String::valueOf).toList());
        }

        /** Det som sparats på eleven, eller standard om inget (eller något trasigt) sparats. */
        public static Lead parse(String s) {
            if (s == null || s.isBlank()) {
                return defaults();
            }
            try {
                return of(java.util.Arrays.stream(s.split(",")).map(x -> Integer.parseInt(x.trim())).toList());
            } catch (RuntimeException e) {
                return defaults();
            }
        }
    }

    public static Size size(int weight) {
        return weight <= 30 ? Size.SMALL : weight >= 80 ? Size.BIG : Size.NORMAL;
    }

    /**
     * Hur många minuter provet behöver: läsa (uppläsningstiden ur materialet), öva ungefär hälften så länge och
     * testprov (två för stora prov) – gånger vikten (50 % = ×1, 100 % = ×1,5, 10 % = ×0,6).
     */
    public static int neededMinutes(int readingMinutes, int weight) {
        int read = readingMinutes > 0 ? readingMinutes : DEFAULT_READING_MINUTES;
        int mock = size(weight) == Size.BIG ? 10 : 5;   // testprov à ca 5 min
        double factor = 0.5 + Math.max(10, Math.min(100, weight)) / 100.0;
        return (int) Math.round((read + read / 2.0 + mock) * factor);
    }

    /** Pluggdagar som behövs: minuterna fördelade på ungefär ett block per dag, plus en buffertdag. */
    public static int neededDays(int minutes) {
        return (int) Math.ceil(minutes / (double) MINUTES_PER_DAY) + 1;
    }

    /**
     * Första pluggdagen: räkna bakåt från dagen före provet tills det finns tillräckligt många pluggdagar – men
     * inte tidigare än {@code maxLead} och inte senare än {@code minLead} dagar före, och aldrig före idag.
     */
    public static LocalDate start(LocalDate today, LocalDate due, Set<DayOfWeek> studyDays, int neededDays,
                                  int minLead, int maxLead) {
        LocalDate earliest = due.minusDays(maxLead);
        LocalDate latest = due.minusDays(minLead);
        LocalDate start = due.minusDays(1);
        int found = 0;
        for (LocalDate d = due.minusDays(1); !d.isBefore(earliest); d = d.minusDays(1)) {
            if (studyDays == null || studyDays.isEmpty() || studyDays.contains(d.getDayOfWeek())) {
                found++;
                start = d;
                if (found >= neededDays) {
                    break;
                }
            }
        }
        if (start.isAfter(latest)) {
            start = latest;
        }
        if (start.isBefore(earliest)) {
            start = earliest;
        }
        return start.isBefore(today) ? today : start;
    }
}
