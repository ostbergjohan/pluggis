package se.ostberg.pluggis.stats;

import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import se.ostberg.pluggis.config.PluggisProperties;
import se.ostberg.pluggis.flashcards.FlashcardService;
import se.ostberg.pluggis.homework.Homework;
import se.ostberg.pluggis.homework.HomeworkService;
import se.ostberg.pluggis.planning.PlanItem;
import se.ostberg.pluggis.planning.PlanItemRepository;
import se.ostberg.pluggis.rewards.PointEvent;
import se.ostberg.pluggis.rewards.PointEventRepository;
import se.ostberg.pluggis.session.StudySession;
import se.ostberg.pluggis.session.StudySessionService;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Statistik till föräldravyn: per dag och totalt, plus träffsäkerhet per kortlek. */
@Service
public class StatsService {

    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(StatsService.class);

    public record DayStat(LocalDate day, long minutes, int sessions, int cardsReviewed, int cardsCorrect,
                          int planItemsDone, long points) {
    }

    public record DeckAccuracy(long deckId, String name, long cards, long learned, int reviewed, int correct) {
    }

    /** Ett pass eller en övning, för "Senaste" i föräldravyn. */
    /** {@code practice}: en övning i appen eller på Tab5 (quiz, testprov, lyssna …), annars ett pluggpass. */
    public record Recent(String task, Instant startedAt, long minutes, boolean practice) {
    }

    public record Stats(String deviceId, int days, List<DayStat> perDay,
                        long totalMinutes, int totalSessions, int totalCardsReviewed, int totalCardsCorrect,
                        int totalPlanItemsDone, long totalPoints, int activeDays,
                        List<DeckAccuracy> decks, int openHomework, int upcomingTests, List<Recent> recent) {
    }

    private final ReviewLogRepository reviews;
    private final StudySessionService sessions;
    private final PointEventRepository points;
    private final PlanItemRepository planItems;
    private final FlashcardService flashcards;
    private final HomeworkService homework;
    private final PluggisProperties props;

    public StatsService(ReviewLogRepository reviews, StudySessionService sessions, PointEventRepository points,
                        PlanItemRepository planItems, FlashcardService flashcards, HomeworkService homework,
                        PluggisProperties props) {
        this.reviews = reviews;
        this.sessions = sessions;
        this.points = points;
        this.planItems = planItems;
        this.flashcards = flashcards;
        this.homework = homework;
        this.props = props;
    }

    @EventListener
    @Transactional
    public void onCardGraded(FlashcardService.CardGraded e) {
        Instant now = Instant.now();
        Long deckId = e.card().getDeckId();
        Long homeworkId = deckId == null ? null : flashcards.deck(deckId).map(d -> d.getHomeworkId()).orElse(null);
        reviews.save(new ReviewLog(e.deviceId(), e.card().getId(), deckId, e.correct(),
                LocalDate.now(props.zone()), now).withText(e.card().getFront(), e.card().getBack())
                .withSource(homeworkId, "PRACTICE"));
    }

    /** Läxan är borttagen: dess svar tas bort också (frågor och % per läxa, svårt just nu). */
    @Transactional
    public int deleteForHomework(long homeworkId) {
        int n = reviews.deleteByHomework(homeworkId);
        if (n > 0) {
            log.info("Tog bort {} svar för borttagen läxa {}", n, homeworkId);
        }
        return n;
    }

    /** Ett svar utanför korten (t.ex. frågorna när eleven lyssnar): räknas per läxa och i "svårt just nu". */
    @Transactional
    public void recordAnswer(String deviceId, Long homeworkId, String question, String answer, boolean correct) {
        reviews.save(new ReviewLog(deviceId, null, null, correct, LocalDate.now(props.zone()), Instant.now())
                .withText(question, answer).withSource(homeworkId, "PRACTICE"));
    }

    /** Testprovets frågor räknas också: rätt = full poäng på frågan. */
    @EventListener
    @Transactional
    public void onExamGraded(se.ostberg.pluggis.exam.MockExamService.ExamGraded e) {
        Instant now = Instant.now();
        LocalDate today = LocalDate.now(props.zone());
        for (var it : e.items()) {
            reviews.save(new ReviewLog(e.deviceId(), null, null, it.points() >= it.max(), today, now)
                    .withText(it.question(), it.answer()).withSource(e.homeworkId(), "EXAM"));
        }
    }

    public record Count(long questions, long correct, int percent) {
        static Count of(long q, long c) {
            return new Count(q, c, q == 0 ? 0 : Math.round(100f * c / q));
        }
    }

    /** En rad per läxa: hur många frågor eleven svarat på och hur stor andel rätt (övningar och testprov). */
    public record HomeworkStats(Long homeworkId, String title, String subject, String kind, LocalDate dueDate,
                                String status, Count total, Count practice, Count exam, Instant lastAt, List<Hard> hard) {
    }

    /** En fråga som är svår just nu: fel minst en gång och inte rätt de två senaste gångerna. */
    public record Hard(String front, String back, int wrong, int right) {
    }

    /** Hur långt bakåt "svårt just nu" tittar. */
    static final int HARD_DAYS = 28;

    /**
     * Svårt just nu: frågor (samma framsida) som eleven svarat fel på och som inte sitter än. En fråga sitter när
     * de två senaste svaren var rätt – då faller den bort och övas inte extra längre.
     */
    static List<Hard> hard(List<ReviewLog> logs, int limit) {
        Map<String, List<ReviewLog>> byFront = new LinkedHashMap<>();
        for (ReviewLog r : logs) {
            if (r.getFront() == null || r.getFront().isBlank()) {
                continue;
            }
            byFront.computeIfAbsent(r.getFront().trim(), k -> new ArrayList<>()).add(r);
        }
        record Cand(Hard hard, boolean lastWrong, Instant last) {
        }
        List<Cand> out = new ArrayList<>();
        for (var en : byFront.entrySet()) {
            List<ReviewLog> list = en.getValue();
            list.sort(java.util.Comparator.comparing(ReviewLog::getReviewedAt, java.util.Comparator.nullsFirst(java.util.Comparator.naturalOrder())));
            int wrong = (int) list.stream().filter(r -> !r.isCorrect()).count();
            int right = list.size() - wrong;
            int n = list.size();
            boolean sits = n >= 2 && list.get(n - 1).isCorrect() && list.get(n - 2).isCorrect();
            if (wrong == 0 || sits) {
                continue;
            }
            ReviewLog last = list.get(n - 1);
            String back = list.stream().map(ReviewLog::getBack).filter(b -> b != null && !b.isBlank())
                    .reduce((a, b) -> b).orElse(null);
            out.add(new Cand(new Hard(en.getKey(), back, wrong, right), !last.isCorrect(), last.getReviewedAt()));
        }
        // senast fel först, sedan flest fel, sedan senast övad
        out.sort(java.util.Comparator.comparing((Cand c) -> !c.lastWrong())
                .thenComparing(c -> -c.hard().wrong())
                .thenComparing(Cand::last, java.util.Comparator.nullsLast(java.util.Comparator.reverseOrder())));
        return out.stream().limit(limit).map(Cand::hard).toList();
    }

    /** Svårt just nu för en läxa – används när snabbquiz, lucktext och testprov skapas. */
    @Transactional(readOnly = true)
    public List<Hard> hardNow(Long homeworkId, int limit) {
        if (homeworkId == null) {
            return List.of();
        }
        LocalDate from = LocalDate.now(props.zone()).minusDays(HARD_DAYS);
        return hard(new ArrayList<>(reviews.findByHomeworkIdAndReviewedOnGreaterThanEqual(homeworkId, from)), limit);
    }

    @Transactional(readOnly = true)
    public List<HomeworkStats> perHomework(String deviceId) {
        // läxa (null = utan läxa) -> [övningar frågor, övningar rätt, testprov frågor, testprov rätt]
        Map<Long, long[]> acc = new LinkedHashMap<>();
        Map<Long, Instant> last = new java.util.HashMap<>();
        Map<Long, Long> deckToHomework = new java.util.HashMap<>();
        for (Object[] row : reviews.perHomework(deviceId)) {
            Long hw = (Long) row[0];
            Long deckId = (Long) row[1];
            if (hw == null && deckId != null) {   // äldre svar: läxan via kortleken om den finns kvar
                long found = deckToHomework.computeIfAbsent(deckId,
                        id -> flashcards.deck(id).map(d -> d.getHomeworkId()).filter(x -> x != null).orElse(-1L));
                hw = found == -1L ? null : found;
            }
            if (hw != null && homework.get(hw).isEmpty()) {
                hw = null;   // läxan är borttagen: räknas som "utan läxa"
            }
            boolean exam = "EXAM".equals(row[2]);
            long q = ((Number) row[3]).longValue();
            long c = row[4] == null ? 0 : ((Number) row[4]).longValue();
            long[] a = acc.computeIfAbsent(hw, k -> new long[4]);
            a[exam ? 2 : 0] += q;
            a[exam ? 3 : 1] += c;
            Instant at = (Instant) row[5];
            if (at != null) {
                last.merge(hw, at, (x, y) -> x.isAfter(y) ? x : y);
            }
        }
        // svårt just nu per läxa (de senaste veckorna; äldre svar via kortleken)
        Map<Long, List<ReviewLog>> recentByHw = new java.util.HashMap<>();
        for (ReviewLog r : reviews.findByDeviceIdAndReviewedOnGreaterThanEqual(deviceId, LocalDate.now(props.zone()).minusDays(HARD_DAYS))) {
            Long hw = r.getHomeworkId();
            if (hw == null && r.getDeckId() != null) {
                Long found = deckToHomework.computeIfAbsent(r.getDeckId(),
                        id -> flashcards.deck(id).map(d -> d.getHomeworkId()).filter(x -> x != null).orElse(-1L));
                hw = found == -1L ? null : found;
            }
            if (hw != null && acc.containsKey(hw)) {
                recentByHw.computeIfAbsent(hw, k -> new ArrayList<>()).add(r);
            } else {
                recentByHw.computeIfAbsent(null, k -> new ArrayList<>()).add(r);
            }
        }
        List<HomeworkStats> out = new ArrayList<>();
        for (var en : acc.entrySet()) {
            long[] a = en.getValue();
            java.util.Optional<Homework> h = en.getKey() == null ? java.util.Optional.empty() : homework.get(en.getKey());
            out.add(new HomeworkStats(en.getKey(),
                    h.map(Homework::getTitle).orElse(null), h.map(Homework::getSubject).orElse(null),
                    h.map(x -> x.getKind().name()).orElse(null), h.map(Homework::getDueDate).orElse(null),
                    h.map(x -> x.getStatus().name()).orElse(null),
                    Count.of(a[0] + a[2], a[1] + a[3]), Count.of(a[0], a[1]), Count.of(a[2], a[3]), last.get(en.getKey()),
                    hard(recentByHw.getOrDefault(en.getKey(), new ArrayList<>()), 10)));
        }
        out.sort(java.util.Comparator.comparing(HomeworkStats::lastAt,
                java.util.Comparator.nullsLast(java.util.Comparator.reverseOrder())));
        return out;
    }

    @Transactional(readOnly = true)
    public Stats stats(String deviceId, int days) {
        int n = Math.max(1, Math.min(90, days));
        ZoneId zone = props.zone();
        LocalDate today = LocalDate.now(zone);
        LocalDate from = today.minusDays(n - 1L);
        Instant fromInstant = from.atStartOfDay(zone).toInstant();

        Map<LocalDate, long[]> acc = new LinkedHashMap<>(); // minutes, sessions, reviewed, correct, planDone, points
        for (int i = 0; i < n; i++) {
            acc.put(from.plusDays(i), new long[6]);
        }

        List<Recent> recent = new java.util.ArrayList<>();
        for (StudySession s : sessions.since(deviceId, fromInstant)) {
            Instant fin = s.getFinishedAt() != null ? s.getFinishedAt() : Instant.now();
            recent.add(new Recent(s.getTask(), s.getStartedAt(),
                    Math.max(0, Math.min(Duration.between(s.getStartedAt(), fin).toMinutes(), s.getPlannedMinutes())),
                    "Övning i appen".equals(s.getSummary())));
            long[] a = acc.get(s.getStartedAt().atZone(zone).toLocalDate());
            if (a == null) {
                continue;
            }
            Instant end = s.getFinishedAt() != null ? s.getFinishedAt() : Instant.now();
            long minutes = Math.min(Duration.between(s.getStartedAt(), end).toMinutes(), s.getPlannedMinutes());
            a[0] += Math.max(0, minutes);
            a[1]++;
        }
        for (ReviewLog r : reviews.findByDeviceIdAndReviewedOnGreaterThanEqual(deviceId, from)) {
            long[] a = acc.get(r.getReviewedOn());
            if (a != null) {
                a[2]++;
                if (r.isCorrect()) {
                    a[3]++;
                }
            }
        }
        for (PlanItem p : planItems.findByDoneTrueAndDoneAtAfter(fromInstant)) {
            long[] a = acc.get(p.getDoneAt().atZone(zone).toLocalDate());
            if (a != null) {
                a[4]++;
            }
        }
        for (PointEvent p : points.findByDeviceIdAndAwardedOnGreaterThanEqual(deviceId, from)) {
            long[] a = acc.get(p.getAwardedOn());
            if (a != null) {
                a[5] += p.getPoints();
            }
        }

        List<DayStat> perDay = new ArrayList<>();
        acc.forEach((day, a) -> perDay.add(new DayStat(day, a[0], (int) a[1], (int) a[2], (int) a[3], (int) a[4], a[5])));

        Map<Long, int[]> perDeck = new LinkedHashMap<>();
        for (ReviewLog r : reviews.findByDeviceIdAndReviewedOnGreaterThanEqual(deviceId, from)) {
            int[] d = perDeck.computeIfAbsent(r.getDeckId(), k -> new int[2]);
            d[0]++;
            if (r.isCorrect()) {
                d[1]++;
            }
        }
        List<DeckAccuracy> decks = flashcards.decksWithStats().stream()
                .map(ds -> {
                    int[] d = perDeck.getOrDefault(ds.deck().getId(), new int[2]);
                    return new DeckAccuracy(ds.deck().getId(), ds.deck().getName(), ds.cards(), ds.learned(), d[0], d[1]);
                })
                .toList();

        List<Homework> open = homework.openSchoolwork();
        int upcomingTests = (int) open.stream()
                .filter(h -> h.getKind() == Homework.Kind.TEST && h.getDueDate() != null && !h.getDueDate().isBefore(today))
                .count();

        return new Stats(deviceId, n, perDay,
                perDay.stream().mapToLong(DayStat::minutes).sum(),
                perDay.stream().mapToInt(DayStat::sessions).sum(),
                perDay.stream().mapToInt(DayStat::cardsReviewed).sum(),
                perDay.stream().mapToInt(DayStat::cardsCorrect).sum(),
                perDay.stream().mapToInt(DayStat::planItemsDone).sum(),
                perDay.stream().mapToLong(DayStat::points).sum(),
                (int) perDay.stream().filter(d -> d.minutes() > 0 || d.cardsReviewed() > 0 || d.planItemsDone() > 0).count(),
                decks, open.size(), upcomingTests,
                recent.stream().sorted(java.util.Comparator.comparing(Recent::startedAt).reversed()).limit(300).toList());   // alla pass i perioden – översikten visar dem per dag
    }
}
