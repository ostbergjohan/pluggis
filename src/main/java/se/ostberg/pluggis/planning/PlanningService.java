package se.ostberg.pluggis.planning;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import se.ostberg.pluggis.claude.ClaudeClient;
import se.ostberg.pluggis.config.PluggisProperties;
import se.ostberg.pluggis.homework.Homework;
import se.ostberg.pluggis.homework.HomeworkService;
import se.ostberg.pluggis.rewards.RewardsService;
import se.ostberg.pluggis.support.JsonExtract;
import se.ostberg.pluggis.support.Prompts;

import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Gör om "vad som ingår" i en läxa eller ett prov till en dag-för-dag-plan med små, konkreta moment.
 * Claude delar upp materialet (sidor, avsnitt, begrepp); finns inget svar används en enkel reservplan.
 * Planen görs om när innehåll eller datum ändras – avbockade moment ligger kvar.
 */
@Service
public class PlanningService {

    private static final Logger log = LoggerFactory.getLogger(PlanningService.class);
    private static final DateTimeFormatter DAY_LABEL = DateTimeFormatter.ofPattern("EEEE d MMMM", Locale.forLanguageTag("sv-SE"));

    public record PlanResult(Homework homework, List<PlanItem> items, String note) {
    }

    public record TodayItem(PlanItem item, String homeworkTitle, LocalDate homeworkDue,
                            Homework.Kind homeworkKind, boolean overdue) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    record GeneratedPlan(List<GeneratedItem> items, String note, List<String> cheers, List<String> dayCheers) {
        GeneratedPlan(List<GeneratedItem> items, String note) {
            this(items, note, null, null);
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    record GeneratedItem(String date, String task, Integer minutes, String type, String cheer) {
        GeneratedItem(String date, String task, Integer minutes, String type) {
            this(date, task, minutes, type, null);
        }
    }

    /** Peppens ton till Claude (elevens inställning). */
    static String cheerToneText(String tone) {
        return switch (tone) {
            case "CALM" -> "LUGN – varm och konkret, inga utrop eller svordomar";
            case "PEPPY" -> "PEPPIG – energisk, utrop och emoji går bra, inga svordomar";
            default -> "RÅ – som en kompis i samma ålder: kaxig, rolig och får svära lite (t.ex. \"fan vad grym du är\", "
                    + "\"jävligt snyggt\"), men aldrig nedsättande eller grovt";
        };
    }

    private final PlanItemRepository repo;
    private final HomeworkService homework;
    private final RewardsService rewards;
    private final ClaudeClient claude;
    private final Prompts prompts;
    private final PluggisProperties props;
    private final ObjectMapper mapper;

    private final se.ostberg.pluggis.student.StudentService students;
    private org.springframework.context.ApplicationEventPublisher events = e -> { };

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setEvents(org.springframework.context.ApplicationEventPublisher events) {
        this.events = events;
    }

    /** Läxornas inlästa material: avgör om det finns något att planera och hur lång tid läsningen tar. */
    private se.ostberg.pluggis.homework.MaterialRepository materials;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setMaterials(se.ostberg.pluggis.homework.MaterialRepository materials) {
        this.materials = materials;
    }

    public PlanningService(PlanItemRepository repo, HomeworkService homework, RewardsService rewards,
                           ClaudeClient claude, Prompts prompts, PluggisProperties props, ObjectMapper mapper,
                           se.ostberg.pluggis.student.StudentService students) {
        this.students = students;
        this.repo = repo;
        this.homework = homework;
        this.rewards = rewards;
        this.claude = claude;
        this.prompts = prompts;
        this.props = props;
        this.mapper = mapper;
    }

    /** Aktuell elevs pluggdagar, annars konfigurationens. */
    public java.util.Set<java.time.DayOfWeek> studyDays() {
        String d = students.current().getStudyDays();
        if (d != null && !d.isBlank()) {
            java.util.Set<java.time.DayOfWeek> out = java.util.EnumSet.noneOf(java.time.DayOfWeek.class);
            for (String part : d.split(",")) {
                try {
                    out.add(java.time.DayOfWeek.valueOf(part.trim()));
                } catch (IllegalArgumentException ignored) {
                    // okänd dag
                }
            }
            if (!out.isEmpty()) {
                return out;
            }
        }
        return props.studyDays();
    }

    /** Aktuell elevs max minuter per dag, annars konfigurationens (40). */
    /** Föräldrens gränser för när pluggandet inför prov börjar. */
    public PlanStart.Lead planLead() {
        return PlanStart.Lead.parse(students.current().getPlanLead());
    }

    /** Lästid för hela materialet (minuter), 0 om inget material med text finns. */
    int readingMinutes(Homework h) {
        if (materials == null || h.getId() == null) {
            return 0;
        }
        long w = 0;
        for (var m : materials.findByHomeworkIdOrderByCreatedAtAsc(h.getId())) {
            if (m.getText() != null) {
                w += words(m.getText());
            }
        }
        return (int) Math.round(w / (double) WORDS_PER_MINUTE);
    }

    /**
     * Prov: pluggdagarna börjar när provets storlek kräver det (räknat i koden, inom föräldrens gränser) – inte
     * redan idag för ett prov om en månad. Läxor/inlämningar får alla dagar fram till datumet som förut.
     */
    List<LocalDate> startWindow(Homework h, List<LocalDate> days, LocalDate today) {
        if (h.getKind() != Homework.Kind.TEST || h.getDueDate() == null || days.isEmpty()) {
            return days;
        }
        PlanStart.Size size = PlanStart.size(h.weightOrDefault());
        PlanStart.Lead lead = planLead();
        int minutes = PlanStart.neededMinutes(readingMinutes(h), h.weightOrDefault());
        int need = PlanStart.neededDays(minutes);
        LocalDate start = PlanStart.start(today, h.getDueDate(), studyDays(), need, lead.min(size), lead.max(size));
        List<LocalDate> window = days.stream().filter(d -> !d.isBefore(start)).toList();
        log.info("Läxa {}: {} prov (vikt {} %), ca {} min → {} pluggdagar, börjar {} (gränser {}–{} dagar före)",
                h.getId(), size.name().toLowerCase(java.util.Locale.ROOT), h.weightOrDefault(), minutes, need, start,
                lead.min(size), lead.max(size));
        return window.isEmpty() ? days : window;
    }

    /** Hur långt fram utfyllnaden görs. */
    static final int FILL_DAYS = 21;

    /**
     * Fyller varje pluggdag upp till max per dag: det som inte redan är planerat fylls med övningspass och "lyssna
     * och repetera" för den läxa eller det prov som ligger närmast i tid (och vars plan omfattar dagen). Görs om
     * varje gång en plan ändras, så utfyllnaden flyttar sig när riktiga moment tillkommer.
     */
    public void fillDays() {
        LocalDate today = todayDate(), end = today.plusDays(FILL_DAYS);
        int removed = repo.deleteOpenFillersFrom(today);
        java.util.Map<LocalDate, Integer> load = new java.util.HashMap<>();
        java.util.Set<Long> planned = new HashSet<>();
        java.util.Set<LocalDate> listenDays = new HashSet<>();   // dagar som redan har ett läsmoment
        for (PlanItem i : repo.findByPlanDateBetweenOrderByPlanDateAscIdAsc(today, end)) {
            load.merge(i.getPlanDate(), i.getMinutes(), Integer::sum);
            if (i.getType() == PlanItem.Type.READ) {
                listenDays.add(i.getPlanDate());
            }
        }
        // läxor och prov med en plan, och dagarna planen får använda
        java.util.Map<Homework, Set<LocalDate>> windows = new java.util.LinkedHashMap<>();
        for (Homework h : homework.openSchoolwork()) {
            if (h.getDueDate() == null || !h.getDueDate().isAfter(today) || h.isManualPlan()) {
                continue;
            }
            if (repo.findByHomeworkIdOrderByPlanDateAscIdAsc(h.getId()).stream().noneMatch(i -> !i.isFiller())) {
                continue;   // ingen plan (t.ex. inget innehåll än): inget att fylla ut med
            }
            planned.add(h.getId());
            windows.put(h, new HashSet<>(startWindow(h, PlanDays.available(today, h.getDueDate(), studyDays()), today)));
        }
        int max = maxMinutesPerDay(), added = 0;
        List<PlanItem> fill = new ArrayList<>();
        java.util.Map<Long, Integer> turn = new HashMap<>();
        for (LocalDate d = today; !d.isAfter(end); d = d.plusDays(1)) {
            final LocalDate day = d;
            Homework pick = windows.entrySet().stream().filter(e -> e.getValue().contains(day)).map(java.util.Map.Entry::getKey)
                    .min(java.util.Comparator.comparing(Homework::getDueDate)
                            .thenComparing(h -> h.getKind() == Homework.Kind.TEST ? 0 : 1)).orElse(null);
            if (pick == null) {
                continue;
            }
            int room = max - load.getOrDefault(day, 0);
            while (room >= MIN_ITEM_MINUTES) {
                // Lyssna med frågor i första hand: varannan utfyllnad, och alltid först en dag utan läsmoment
                int n = turn.merge(pick.getId(), 1, Integer::sum);
                int minutes = Math.min(25, room);
                boolean dayHasListen = fill.stream().anyMatch(f -> f.getPlanDate().equals(day) && f.getType() == PlanItem.Type.READ)
                        || listenDays.contains(day);
                boolean listen = !dayHasListen || n % 2 == 1;
                fill.add(PlanItem.filler(pick.getId(), day,
                        (listen ? "Lyssna med frågor: " : "Övningspass: ") + pick.getTitle(), minutes,
                        listen ? PlanItem.Type.READ : PlanItem.Type.PRACTICE));
                room -= minutes;
                added += minutes;
            }
        }
        repo.saveAll(fill);
        if (removed > 0 || !fill.isEmpty()) {
            log.info("Utfyllnad upp till {} min/dag: {} moment, {} min ({} gamla borttagna)", max, fill.size(), added, removed);
        }
    }

    /** Ont om tid inför ett prov: hur mycket som behövs och hur mycket som ryms under vanliga max. */
    record Crunch(int need, int room, boolean active) {
    }

    /** Räknas i koden: behöver provet mer tid än som ryms under max de dagar som är kvar? */
    Crunch crunch(Homework h, List<LocalDate> days, List<PlanItem> done) {
        if (h.getKind() != Homework.Kind.TEST || days.isEmpty()) {
            return new Crunch(0, 0, false);
        }
        int estimate = PlanStart.neededMinutes(readingMinutes(h), h.weightOrDefault())
                - done.stream().mapToInt(PlanItem::getMinutes).sum();
        // Det som redan var planerat men inte gjort (t.ex. uppskjutet) ska också hinnas med – det försvinner inte
        // bara för att det är färre dagar kvar
        int planned = repo.findByHomeworkIdOrderByPlanDateAscIdAsc(h.getId()).stream()
                .filter(i -> !i.isDone()).mapToInt(PlanItem::getMinutes).sum();
        int need = Math.max(estimate, planned);
        java.util.Map<LocalDate, Integer> busyNow = busyMinutes(h, days);
        int room = days.stream().mapToInt(d -> Math.max(0, maxMinutesPerDay() - busyNow.getOrDefault(d, 0))).sum();
        // Sent ute: färre pluggdagar kvar än provet borde ha haft (t.ex. uppskjutet eller inlagt sent) – då ska de
        // sista dagarna fyllas upp till taket för tidsbrist, inte bara räcka till uppskattningen
        boolean late = days.size() < PlanStart.neededDays(Math.max(estimate, 0));
        boolean active = crunchMinutesPerDay() > maxMinutesPerDay() && (late || need > room * 0.8);
        if (active && late) {
            int full = days.subList(Math.max(0, days.size() - CRUNCH_DAYS), days.size()).stream()
                    .mapToInt(d -> Math.max(0, crunchMinutesPerDay() - busyNow.getOrDefault(d, 0))).sum()
                    + days.subList(0, Math.max(0, days.size() - CRUNCH_DAYS)).stream()
                    .mapToInt(d -> Math.max(0, maxMinutesPerDay() - busyNow.getOrDefault(d, 0))).sum();
            need = Math.max(need, full);
        }
        log.info("Läxa {}: behöver ca {} min till provet (uppskattat {}, ogjort i planen {}), {} min ryms under max {} min/dag på {} dagar – {}",
                h.getId(), need, estimate, planned, room, maxMinutesPerDay(), days.size(),
                active ? (late ? "sent ute (" + days.size() + " av " + PlanStart.neededDays(Math.max(estimate, 0)) + " pluggdagar kvar), " : "")
                        + "ont om tid, upp till " + crunchMinutesPerDay() + " min de sista dagarna" : "tiden räcker");
        return new Crunch(need, room, active);
    }

    /**
     * Ont om tid: fyll på med övningspass och testprov de sista dagarna tills planen räcker till behovet (inom taket
     * för tidsbrist). Claude kortar ofta ned planen för att hålla max – det här ser till att tiden faktiskt används.
     * Mest läggs på den dag som har mest plats kvar, så att sista kvällen inte blir längst.
     */
    static List<PlanDays.Draft> topUp(String title, List<PlanDays.Draft> drafts, List<LocalDate> crunchDays, int need,
                                      java.util.function.Function<LocalDate, Integer> cap,
                                      java.util.Map<LocalDate, Integer> busy) {
        List<PlanDays.Draft> out = new ArrayList<>(drafts);
        int total = out.stream().mapToInt(PlanDays.Draft::minutes).sum();
        java.util.Map<LocalDate, Integer> load = new java.util.HashMap<>();
        crunchDays.forEach(d -> load.put(d, busy.getOrDefault(d, 0)));
        out.forEach(d -> load.computeIfPresent(d.date(), (k, v) -> v + d.minutes()));
        boolean hasExam = out.stream().anyMatch(d -> d.task().toLowerCase(Locale.ROOT).contains("testprov"));
        int added = 0;
        while (total < need - 10 && added < 12) {
            String task;
            int minutes;
            PlanItem.Type type;
            if (!hasExam) {
                task = "Testprov i Pluggis";
                minutes = EXAM_MINUTES;
                type = PlanItem.Type.REVIEW;
                hasExam = true;
            } else if (added % 2 == 1) {
                task = "Lyssna med frågor: " + title;
                minutes = 25;
                type = PlanItem.Type.READ;
            } else {
                task = "Övningspass: " + title;
                minutes = 25;
                type = PlanItem.Type.PRACTICE;
            }
            final int m = minutes;
            LocalDate day = crunchDays.stream()
                    .filter(d -> load.get(d) + m <= cap.apply(d))
                    .max(java.util.Comparator.comparing((LocalDate d) -> cap.apply(d) - load.get(d))
                            .thenComparing(java.util.Comparator.reverseOrder()))
                    .orElse(null);
            if (day == null) {
                break;
            }
            out.add(new PlanDays.Draft(day, task, minutes, type));
            load.merge(day, minutes, Integer::sum);
            total += minutes;
            added++;
        }
        out.sort(java.util.Comparator.comparing(PlanDays.Draft::date));
        return out;
    }

    /** Så många dagar före provet som får gå upp till {@link #crunchMinutesPerDay()} när tiden inte räcker. */
    static final int CRUNCH_DAYS = 3;

    /** Ont om tid inför prov: högst så här mycket de sista dagarna (0 = av). Standard 120 min. */
    public int crunchMinutesPerDay() {
        Integer m = students.current().getCrunchMinutesPerDay();
        return m == null ? 120 : Math.max(0, m);
    }

    /** Taket per dag: de sista dagarna före ett prov får gå upp när det inte ryms (annars vanliga max). */
    java.util.function.Function<LocalDate, Integer> crunchCap(Homework h, List<LocalDate> days) {
        int max = maxMinutesPerDay(), crunch = crunchMinutesPerDay();
        if (h.getKind() != Homework.Kind.TEST || crunch <= max || days.isEmpty()) {
            return d -> max;
        }
        java.util.Set<LocalDate> last = new java.util.HashSet<>(days.subList(Math.max(0, days.size() - CRUNCH_DAYS), days.size()));
        return d -> last.contains(d) ? crunch : max;
    }

    public int maxMinutesPerDay() {
        Integer m = students.current().getMaxMinutesPerDay();
        return m != null && m > 0 ? m : props.maxMinutesPerDay();
    }

    /** Hur "Planera om allt" går för en elev – visas i admin medan det pågår och efteråt. */
    public record ReplanStatus(boolean running, int total, int done, List<String> skipped, List<String> failed,
                               java.time.Instant finishedAt) {
        static ReplanStatus idle() {
            return new ReplanStatus(false, 0, 0, List.of(), List.of(), null);
        }
    }

    private final java.util.Map<Long, ReplanStatus> replanStatus = new java.util.concurrent.ConcurrentHashMap<>();

    public ReplanStatus replanStatus() {
        return replanStatus.getOrDefault(se.ostberg.pluggis.student.StudentContext.currentOrDefault(), ReplanStatus.idle());
    }

    public boolean replanRunning() {
        return replanStatus().running();
    }

    /** Om jobbet dog innan det hann sätta sitt eget läge: inte "pågår" för alltid. */
    public void ensureReplanStopped() {
        Long student = se.ostberg.pluggis.student.StudentContext.currentOrDefault();
        ReplanStatus st = replanStatus.get(student);
        if (st != null && st.running()) {
            replanStatus.put(student, new ReplanStatus(false, st.total(), st.done(), st.skipped(), st.failed(), java.time.Instant.now()));
        }
    }

    /** Markeras direkt när "Planera om allt" startas, så att appen ser att det pågår innan jobbet hunnit börja. */
    public void markReplanStarting() {
        replanStatus.put(se.ostberg.pluggis.student.StudentContext.currentOrDefault(),
                new ReplanStatus(true, 0, 0, List.of(), List.of(), null));
    }

    /** Gör om alla befintliga planer för aktuell elev (t.ex. efter ändrade pluggtider). Returnerar antal. */
    public int replanAll() {
        Long student = se.ostberg.pluggis.student.StudentContext.currentOrDefault();
        LocalDate today = todayDate();
        List<Homework> open = new ArrayList<>(homework.openSchoolwork());
        // Närmast deadline först; samma dag → viktigast först
        open.sort(java.util.Comparator.comparing(Homework::getDueDate, java.util.Comparator.nullsLast(java.util.Comparator.naturalOrder()))
                .thenComparing(Homework::weightOrDefault, java.util.Comparator.reverseOrder()));
        List<Homework> todo = new ArrayList<>();
        List<String> skipped = new ArrayList<>();
        // Allt med datum framåt planeras – även det som inte planerats förut. Bara det föräldern flyttat för hand lämnas.
        for (Homework h : open) {
            if (h.getDueDate() == null) {
                skipped.add(h.getTitle() + " (saknar datum)");
                log.info("Planera om allt: hoppar över läxa {} – saknar datum", h.getId());
            } else if (h.getDueDate().isBefore(today)) {
                continue;   // passerat – inget att planera
            } else if (h.isManualPlan()) {
                skipped.add(h.getTitle() + " (flyttad för hand – tryck Planera på läxan)");
                log.info("Planera om allt: hoppar över läxa {} – flyttad för hand", h.getId());
            } else if (!hasContent(h)) {
                repo.deleteOpenForHomework(h.getId());
                skipped.add(h.getTitle() + " (inget innehåll än – lägg in vad som ingår eller material)");
                log.info("Planera om allt: hoppar över läxa {} – inget innehåll eller material än", h.getId());
            } else {
                todo.add(h);
            }
        }
        log.info("Planera om allt, elev {}: {} läxor att planera om, {} hoppas över", student, todo.size(), skipped.size());
        List<String> failed = new ArrayList<>();
        long allStart = System.nanoTime();
        replanStatus.put(student, new ReplanStatus(true, todo.size(), 0, List.copyOf(skipped), List.of(), null));
        int n = 0;
        try {
            for (Homework h : todo) {
                try {
                    plan(h.getId());
                    n++;
                } catch (RuntimeException e) {
                    log.warn("Kunde inte planera om läxa {}: {}", h.getId(), e.toString());
                    failed.add(h.getTitle() + " (" + e.getMessage() + ")");
                }
                replanStatus.put(student, new ReplanStatus(true, todo.size(), n + failed.size(), List.copyOf(skipped),
                        List.copyOf(failed), null));
            }
        } finally {
            replanStatus.put(student, new ReplanStatus(false, todo.size(), n + failed.size(), List.copyOf(skipped),
                    List.copyOf(failed), java.time.Instant.now()));
        }
        log.info("Planera om allt, elev {}: klart på {} s – {} gjorda, {} misslyckade, {} hoppades över",
                student, (System.nanoTime() - allStart) / 1_000_000_000, n, failed.size(), skipped.size());
        return n;
    }

    /** Gör (om) planen. Avsiktligt utan omslutande transaktion – Claude-anropet tar några sekunder. */
    public PlanResult plan(long homeworkId) {
        Homework h = homework.get(homeworkId)
                .orElseThrow(() -> new IllegalArgumentException("Hittade ingen läxa med id " + homeworkId));
        if (h.isOther()) {
            throw new IllegalArgumentException("Det här är markerat som annat (inte läxa eller prov) och planeras inte");
        }
        if (h.getDueDate() == null) {
            throw new IllegalArgumentException("Läxan saknar datum – ange när den ska in eller när provet är");
        }
        if (!hasContent(h)) {
            // Utan innehåll blir planen bara gissningar – den kommer med när material eller "vad som ingår" finns
            int removed = repo.deleteOpenForHomework(homeworkId);
            if (removed > 0) {
                changed();
            }
            log.info("Läxa {} planeras inte: inget innehåll eller material än{}", homeworkId,
                    removed > 0 ? " (" + removed + " gamla moment borttagna)" : "");
            throw new IllegalArgumentException("Inget att planera än – lägg in vad som ingår eller ladda upp material först");
        }
        LocalDate today = todayDate();
        List<PlanItem> done = repo.findByHomeworkIdOrderByPlanDateAscIdAsc(homeworkId).stream()
                .filter(PlanItem::isDone).toList();
        List<LocalDate> days = startWindow(h, PlanDays.available(today, h.getDueDate(), studyDays()), today);

        long start = System.nanoTime();
        log.info("Planerar läxa {} ({}, {} till {}): {} pluggdagar, {} moment redan klara, max {} min/dag",
                homeworkId, h.getKind(), h.getKind() == Homework.Kind.TEST ? "prov" : "inlämning", h.getDueDate(),
                days.size(), done.size(), maxMinutesPerDay());
        if (days.isEmpty()) {
            log.warn("Läxa {}: inga pluggdagar kvar före {} – kolla pluggdagarna under Planering", homeworkId, h.getDueDate());
        }
        List<PlanDays.Draft> drafts;
        String note = null;
        String source = "Claude";
        GeneratedPlan generated = null;
        try {
            generated = askClaude(h, days, done);
            drafts = validate(generated, days);
            note = generated.note();
            if (drafts.isEmpty()) {
                log.warn("Läxa {}: Claudes plan hade inga giltiga moment (fel datum eller tom) – använder reservplan", homeworkId);
            }
        } catch (RuntimeException e) {
            log.warn("Kunde inte göra plan med Claude för läxa {}: {} – använder reservplan", homeworkId, e.toString());
            drafts = List.of();
        }
        if (drafts.isEmpty()) {
            source = "reservplan";
            drafts = PlanDays.fallback(h, remainingSteps(h, done), days, h.getDeckId() != null);
        }

        // Läsmoment med sidor: minuterna räknas ur materialets uppläsningstid i stället för Claudes gissning
        drafts = readingMinutes(drafts, pageMinutes(h));

        // Ont om tid inför provet: se till att planen räcker till behovet, upp till taket de sista dagarna
        Crunch cr = crunch(h, days, done);
        if (cr.active()) {
            int before = drafts.stream().mapToInt(PlanDays.Draft::minutes).sum();
            List<LocalDate> crunchDays = days.subList(Math.max(0, days.size() - CRUNCH_DAYS), days.size());
            drafts = topUp(h.getTitle(), drafts, crunchDays, cr.need(), crunchCap(h, days), busyMinutes(h, days));
            int after = drafts.stream().mapToInt(PlanDays.Draft::minutes).sum();
            if (after > before) {
                log.info("Läxa {}: ont om tid – planen fylldes på från {} till {} min (behov ca {})", homeworkId, before,
                        after, cr.need());
            }
        }

        // Hård spärr: Claude får förslag, men koden ser till att max per dag håller
        PlanDays.Fitted fitted = PlanDays.fitToBudget(drafts, days, busyMinutes(h, days), maxMinutesPerDay());
        if (fitted.overflowMinutes() > 0 && h.getKind() == Homework.Kind.TEST && crunchMinutesPerDay() > maxMinutesPerDay()) {
            // Ont om tid inför provet (t.ex. uppskjutet): de sista dagarna får gå upp till taket för tidsbrist
            PlanDays.Fitted crunch = PlanDays.fitToBudget(drafts, days, busyMinutes(h, days), crunchCap(h, days));
            if (crunch.overflowMinutes() < fitted.overflowMinutes()) {
                fitted = crunch;
                String info = "Ont om tid inför provet – de sista dagarna har mer plugg än vanligt (högst "
                        + crunchMinutesPerDay() + " min/dag).";
                note = note == null || note.isBlank() ? info : note + " " + info;
                log.info("Läxa {}: ont om tid – de sista {} dagarna får gå upp till {} min", homeworkId, CRUNCH_DAYS,
                        crunchMinutesPerDay());
            }
        }
        drafts = fitted.drafts();
        if (fitted.overflowMinutes() > 0) {
            String warn = "Det får inte plats inom max " + maxMinutesPerDay() + " min/dag – ca "
                    + fitted.overflowMinutes() + " min för mycket. Höj max eller välj fler pluggdagar.";
            note = note == null || note.isBlank() ? warn : note + " " + warn;
        }

        repo.deleteOpenForHomework(homeworkId);
        if (h.isManualPlan()) {
            homework.setManualPlan(homeworkId, false); // ny plan = Pluggis tar över igen
        }
        // Pepp: varje moments egen rad (hittas på texten), och läxans förråd för allt annat
        java.util.Map<String, String> cheerByTask = new HashMap<>();
        if (generated != null && generated.items() != null) {
            generated.items().stream().filter(g -> g.task() != null && g.cheer() != null && !g.cheer().isBlank())
                    .forEach(g -> cheerByTask.putIfAbsent(g.task().trim(), g.cheer().trim()));
            if (generated.cheers() != null || generated.dayCheers() != null) {
                homework.setCheers(homeworkId, generated.cheers(), generated.dayCheers());
            }
        }
        List<PlanItem> saved = repo.saveAll(drafts.stream()
                .map(d -> {
                    PlanItem p = new PlanItem(homeworkId, d.date(), d.task(), d.minutes(), d.type());
                    p.setCheer(cheerByTask.get(d.task().trim()));
                    return p;
                })
                .toList());
        fillDays();
        changed();
        log.info("Läxa {} planerad ({}): {} moment, {} min, {} dagar, på {} ms{}", homeworkId, source, saved.size(),
                saved.stream().mapToInt(PlanItem::getMinutes).sum(),
                saved.stream().map(PlanItem::getPlanDate).distinct().count(),
                (System.nanoTime() - start) / 1_000_000,
                fitted.overflowMinutes() > 0 ? ", " + fitted.overflowMinutes() + " min fick inte plats" : "");
        return new PlanResult(h, saved, note);
    }

    public void deleteForHomework(long homeworkId) {
        repo.deleteAllForHomework(homeworkId);
        try {
            fillDays();   // dagarna fylls ut med det som finns kvar
        } catch (RuntimeException e) {
            log.warn("Utfyllnad efter borttagen läxa gick inte: {}", e.toString());
        }
        changed();
    }

    private void changed() {
        events.publishEvent(new PlanChanged(se.ostberg.pluggis.student.StudentContext.currentOrDefault()));
    }

    /** Planera om bara om det redan finns en plan (t.ex. när kalendern flyttat datumet). */
    public void replanIfPlanned(long homeworkId) {
        if (homework.get(homeworkId).map(Homework::isOther).orElse(true)) {
            return;   // "annat" (t.ex. aktivitetsdag) planeras inte
        }
        if (!repo.findByHomeworkIdOrderByPlanDateAscIdAsc(homeworkId).isEmpty()) {
            plan(homeworkId);
        }
    }

    /** Dagens moment plus det som inte hanns med tidigare dagar. */
    @Transactional(readOnly = true)
    public List<TodayItem> today() {
        LocalDate today = todayDate();
        Map<Long, Optional<Homework>> cache = new HashMap<>();
        List<TodayItem> out = new ArrayList<>();
        // Det som ligger efter räknas till idag, så att samma läxa blir ett block (inte ett "efter"-block + ett idag-block)
        List<PlanItem> open = grouped(repo.findByDoneFalseAndPlanDateLessThanEqualOrderByPlanDateAscIdAsc(today), i -> today);
        for (PlanItem item : open) {
            Optional<Homework> h = cache.computeIfAbsent(item.getHomeworkId(), homework::get);
            if (h.isEmpty() || h.get().getStatus() != Homework.Status.OPEN) {
                continue;
            }
            out.add(new TodayItem(item, h.get().getTitle(), h.get().getDueDate(), h.get().getKind(),
                    item.getPlanDate().isBefore(today)));
        }
        return out;
    }

    @Transactional(readOnly = true)
    public List<PlanItem> upcoming(int days) {
        LocalDate today = todayDate();
        return grouped(repo.findByPlanDateBetweenOrderByPlanDateAscIdAsc(today, today.plusDays(Math.max(0, days))));
    }

    @Transactional(readOnly = true)
    public List<PlanItem> forHomework(long homeworkId) {
        return repo.findByHomeworkIdOrderByPlanDateAscIdAsc(homeworkId);
    }

    /** Ett moment i planen är avbockat (dayDone: allt till och med idag är klart). */
    public record PlanItemCompleted(String deviceId, String task, boolean dayDone, int leftItems, int leftMinutes,
                                    String cheer) {
    }

    /** Senaste peppen per läxa, så att samma rad inte kommer två gånger i rad. */
    private final java.util.Map<Long, String> lastCheer = new java.util.concurrent.ConcurrentHashMap<>();

    /**
     * Peppen när ett moment är klart: hela dagen klar → läxans dagspepp; annars momentets egen rad från planen,
     * eller en rad ur läxans förråd (utfyllnad och egna moment). Null = appen och Tab5 skriver "Bra jobbat!".
     */
    String cheerFor(PlanItem item, boolean dayDone) {
        Homework h = item.getHomeworkId() == null ? null : homework.get(item.getHomeworkId()).orElse(null);
        if (dayDone && h != null && !h.getDayCheers().isEmpty()) {
            return pick(h.getId(), h.getDayCheers());
        }
        if (!dayDone && item.getCheer() != null) {
            return item.getCheer();
        }
        return h == null || h.getCheers().isEmpty() ? null : pick(h.getId(), h.getCheers());
    }

    private String pick(long homeworkId, List<String> lines) {
        String last = lastCheer.get(homeworkId);
        List<String> options = lines.size() > 1 ? lines.stream().filter(l -> !l.equals(last)).toList() : lines;
        String chosen = options.get(java.util.concurrent.ThreadLocalRandom.current().nextInt(options.size()));
        lastCheer.put(homeworkId, chosen);
        return chosen;
    }

    /** Ångra ett avbockat moment (föräldern). Poängen för momentet tas bort. */
    @Transactional
    public Optional<PlanItem> undo(long itemId, String deviceId) {
        return repo.findById(itemId).map(item -> {
            if (item.isDone()) {
                item.markUndone();
                rewards.onPlanItemUndone(deviceId, item.getId());
                changed();
            }
            return item;
        });
    }

    @Transactional
    public Optional<PlanItem> complete(long itemId, String deviceId) {
        return repo.findById(itemId).map(item -> {
            if (!item.isDone()) {
                item.markDone(java.time.Instant.now());
                if (deviceId != null) {
                    rewards.onPlanItemDone(deviceId, item.getId(), item.getTask());
                    // Allt som skulle göras till och med idag är klart → dagen klar
                    LocalDate today = todayDate();
                    List<PlanItem> left = repo.findByDoneFalseAndPlanDateLessThanEqualOrderByPlanDateAscIdAsc(today);
                    boolean dayDone = !item.getPlanDate().isAfter(today) && left.isEmpty();
                    if (dayDone) {
                        rewards.onDayCompleted(deviceId);
                    }
                    // Fyrverkeri och applåder i appen och på Tab5
                    events.publishEvent(new PlanItemCompleted(deviceId, item.getTask(), dayDone, left.size(),
                            left.stream().mapToInt(PlanItem::getMinutes).sum(), cheerFor(item, dayDone)));
                }
                changed();
            }
            return item;
        });
    }

    @Transactional(readOnly = true)
    public String summaryForPrompt() {
        List<TodayItem> items = today();
        StringBuilder sb = new StringBuilder();
        for (Progress p : progress()) {
            sb.append("- ").append(p.kind() == Homework.Kind.TEST ? "Prov " : "Läxa ").append(p.title()).append(": ")
              .append(p.daysLeft() == null ? "" : p.daysLeft() == 0 ? "idag, " : p.daysLeft() == 1 ? "imorgon, "
                      : "om " + p.daysLeft() + " dagar, ")
              .append(p.percent()).append(" % klart").append(p.behind() > 0 ? ", " + p.behind() + " moment ligger efter" : "")
              .append('\n');
        }
        if (!sb.isEmpty()) {
            sb.insert(0, "Framsteg (berätta gärna hur långt eleven kommit – det motiverar):\n").append('\n');
        }
        if (items.isEmpty()) {
            return sb.append("Inget planerat idag.").toString();
        }
        sb.append("Idag:\n");
        for (TodayItem t : items) {
            sb.append("- [moment ").append(t.item().getId()).append("] ")
              .append(t.item().getTask())
              .append(" (").append(t.item().getMinutes()).append(" min, ")
              .append(t.homeworkKind() == Homework.Kind.TEST ? "prov " : "läxa ")
              .append(t.homeworkTitle());
            if (t.homeworkDue() != null) {
                sb.append(" ").append(DAY_LABEL.format(t.homeworkDue()));
            }
            sb.append(t.overdue() ? ", ligger efter" : "").append(")\n");
        }
        return sb.toString().trim();
    }

    /** Hur långt en läxa/ett prov har kommit i planen. */
    public record Progress(long homeworkId, String title, Homework.Kind kind, LocalDate dueDate, Long daysLeft,
                           int doneItems, int totalItems, int percent, int minutesLeft, int behind) {
    }

    /** Framsteg för aktuell elevs kommande läxor och prov som har en plan, närmast först. */
    @Transactional(readOnly = true)
    public List<Progress> progress() {
        LocalDate today = todayDate();
        List<Progress> out = new java.util.ArrayList<>();
        for (Homework h : homework.openSchoolwork()) {
            if (h.getDueDate() != null && h.getDueDate().isBefore(today)) {
                continue;
            }
            List<PlanItem> items = repo.findByHomeworkIdOrderByPlanDateAscIdAsc(h.getId());
            if (items.isEmpty()) {
                continue;
            }
            int total = items.stream().mapToInt(PlanItem::getMinutes).sum();
            int done = items.stream().filter(PlanItem::isDone).mapToInt(PlanItem::getMinutes).sum();
            int doneItems = (int) items.stream().filter(PlanItem::isDone).count();
            int behind = (int) items.stream().filter(i -> !i.isDone() && i.getPlanDate().isBefore(today)).count();
            out.add(new Progress(h.getId(), h.getTitle(), h.getKind(), h.getDueDate(),
                    h.getDueDate() == null ? null : java.time.temporal.ChronoUnit.DAYS.between(today, h.getDueDate()),
                    doneItems, items.size(), total == 0 ? 0 : Math.round(100f * done / total), total - done, behind));
        }
        out.sort(java.util.Comparator.comparing(Progress::dueDate, java.util.Comparator.nullsLast(java.util.Comparator.naturalOrder())));
        return out;
    }

    /**
     * Varje natt: läxor och prov med moment som ligger efter (och datum kvar) planeras om, så att det
     * som missats sprids ut inom dagens max i stället för att staplas på dagen efter.
     */
    @org.springframework.scheduling.annotation.Scheduled(cron = "${pluggis.planning.replan-cron:0 30 3 * * *}",
            zone = "${pluggis.timezone:Europe/Stockholm}")
    public void nightlyReplan() {
        for (var student : students.all()) {
            se.ostberg.pluggis.student.StudentContext.run(student.getId(), () -> {
                int n = replanBehind();
                fillDays();
                if (n > 0) {
                    log.info("Natt-omplanering elev {}: {} planer gjorda om", student.getId(), n);
                }
            });
        }
    }

    /** Planerar om aktuell elevs planer som har moment som ligger efter. Returnerar antal. */
    public int replanBehind() {
        LocalDate today = todayDate();
        int n = 0;
        for (Homework h : homework.openSchoolwork()) {
            if (h.getDueDate() == null || h.getDueDate().isBefore(today) || h.isManualPlan()) {
                continue;
            }
            boolean behind = repo.findByHomeworkIdOrderByPlanDateAscIdAsc(h.getId()).stream()
                    .anyMatch(i -> !i.isDone() && i.getPlanDate().isBefore(today));
            if (!behind) {
                continue;
            }
            try {
                plan(h.getId());
                n++;
            } catch (RuntimeException e) {
                log.warn("Kunde inte planera om läxa {}: {}", h.getId(), e.toString());
            }
        }
        return n;
    }

    /**
     * Föräldern drar moment till en dag: {@code ids} i den ordning de ska ligga den dagen.
     * Avbockade moment rörs inte. Inte före idag och inte på/efter provet eller inlämningen.
     * Läxor vars moment flyttats markeras som handplanerade (natten planerar inte om dem).
     */
    @Transactional
    public List<PlanItem> arrangeDay(LocalDate date, List<Long> ids) {
        LocalDate today = todayDate();
        if (date.isBefore(today)) {
            throw new IllegalArgumentException("Det går inte att flytta till en dag som har varit");
        }
        Map<Long, Optional<Homework>> cache = new HashMap<>();
        java.util.Set<Long> moved = new java.util.HashSet<>();
        int order = 0;
        for (Long id : ids) {
            PlanItem item = repo.findById(id).orElseThrow(() -> new IllegalArgumentException("Hittar inte momentet " + id));
            if (item.isDone()) {
                continue;
            }
            Optional<Homework> h = cache.computeIfAbsent(item.getHomeworkId(), homework::get);
            if (h.isPresent() && h.get().getDueDate() != null && !date.isBefore(h.get().getDueDate())) {
                throw new IllegalArgumentException("\"" + item.getTask() + "\" måste vara klart före "
                        + (h.get().getKind() == Homework.Kind.TEST ? "provet" : "inlämningen") + " (" + h.get().getDueDate() + ")");
            }
            if (!date.equals(item.getPlanDate())) {
                moved.add(item.getHomeworkId());
            }
            item.moveTo(date, order++);
        }
        moved.forEach(id -> homework.setManualPlan(id, true));
        changed();
        List<PlanItem> day = new ArrayList<>(repo.findByPlanDateBetweenOrderByPlanDateAscIdAsc(date, date));
        day.sort(PlanItem.ORDER);
        return day;
    }

    /**
     * Ordning inom varje dag: ett block per läxa/prov (ämne) så att eleven inte hoppar mellan ämnen –
     * närmast deadline först, sedan viktigast, och inom blocket i planens ordning.
     * Har föräldern ordnat dagen för hand gäller den ordningen.
     */
    public List<PlanItem> grouped(List<PlanItem> items) {
        return grouped(items, PlanItem::getPlanDate);
    }

    /** Med {@code dayOf} kan t.ex. sådant som ligger efter räknas till idag, så att läxan blir ett block. */
    List<PlanItem> grouped(List<PlanItem> items, java.util.function.Function<PlanItem, LocalDate> dayOf) {
        Map<Long, Optional<Homework>> cache = new HashMap<>();
        java.util.function.Function<Long, Optional<Homework>> hw = id -> cache.computeIfAbsent(id, homework::get);
        java.util.Comparator<Long> byId = java.util.Comparator.nullsLast(java.util.Comparator.naturalOrder());
        java.util.Comparator<Integer> byOrder = java.util.Comparator.nullsLast(java.util.Comparator.naturalOrder());

        Map<LocalDate, List<PlanItem>> days = new java.util.TreeMap<>();
        items.forEach(i -> days.computeIfAbsent(dayOf.apply(i), d -> new ArrayList<>()).add(i));
        List<PlanItem> out = new ArrayList<>(items.size());
        for (List<PlanItem> day : days.values()) {
            boolean manual = day.stream().anyMatch(i -> i.getSortOrder() != null);
            // Ett block per läxa/prov – alltid, även på handordnade dagar
            Map<Long, List<PlanItem>> blocks = new java.util.LinkedHashMap<>();
            day.forEach(i -> blocks.computeIfAbsent(i.getHomeworkId(), k -> new ArrayList<>()).add(i));
            List<Long> order = new ArrayList<>(blocks.keySet());
            if (manual) {
                // Föräldern bestämmer blockens ordning: där blockets första moment ligger
                java.util.function.Function<Long, Integer> first = id -> blocks.get(id).stream().map(PlanItem::getSortOrder)
                        .filter(java.util.Objects::nonNull).min(Integer::compare).orElse(null);
                order.sort(java.util.Comparator.comparing(first, byOrder).thenComparing(id -> id, byId));
                blocks.values().forEach(b -> b.sort(java.util.Comparator.comparing(PlanItem::getSortOrder, byOrder)
                        .thenComparing(PlanItem::getId, byId)));
            } else {
                // Samma ämne bredvid varandra (NO-läxan intill NO-provet); ämnet med närmast deadline/högst vikt först
                java.util.function.Function<Long, String> subj = id -> subjectKey(hw.apply(id).orElse(null), id);
                Map<String, LocalDate> subjDue = new HashMap<>();
                Map<String, Integer> subjWeight = new HashMap<>();
                for (Long id : order) {
                    hw.apply(id).map(Homework::getDueDate).ifPresent(d -> subjDue.merge(subj.apply(id), d, (x, y) -> x.isBefore(y) ? x : y));
                    subjWeight.merge(subj.apply(id), hw.apply(id).map(Homework::weightOrDefault).orElse(50), Math::max);
                }
                java.util.Comparator<LocalDate> dates = java.util.Comparator.nullsLast(java.util.Comparator.naturalOrder());
                order.sort(java.util.Comparator.comparing((Long id) -> subjDue.get(subj.apply(id)), dates)
                        .thenComparing(id -> subjWeight.getOrDefault(subj.apply(id), 50), java.util.Comparator.reverseOrder())
                        .thenComparing(subj)
                        .thenComparing(id -> hw.apply(id).map(Homework::getDueDate).orElse(null), dates)
                        .thenComparing(id -> hw.apply(id).map(Homework::weightOrDefault).orElse(50), java.util.Comparator.reverseOrder())
                        .thenComparing(id -> id, byId));
                blocks.values().forEach(b -> b.sort(java.util.Comparator.comparing(PlanItem::getId, byId)));
            }
            order.forEach(id -> out.addAll(blocks.get(id)));
        }
        return out;
    }

    /** Ämnet som nyckel ("no", "spanska" …); utan ämne räknas läxan som sitt eget ämne. */
    public static String subjectKey(Homework h, Long homeworkId) {
        String s = h == null || h.getSubject() == null ? "" : h.getSubject().trim().toLowerCase(Locale.ROOT);
        return s.isEmpty() ? "läxa-" + homeworkId : s;
    }

    /** Publiceras när en elevs plan har ändrats (för t.ex. Google Kalender). */
    public record PlanChanged(Long studentId) {
    }

    // ---- intern ----

    private GeneratedPlan askClaude(Homework h, List<LocalDate> days, List<PlanItem> done) {
        StringBuilder ask = new StringBuilder();
        ask.append("Idag: ").append(todayDate()).append('\n');
        ask.append(h.getKind() == Homework.Kind.TEST ? "PROV: " : "LÄXA/INLÄMNING: ").append(h.getTitle());
        if (h.getSubject() != null) {
            ask.append(" (").append(h.getSubject()).append(')');
        }
        ask.append("\nDatum för ").append(h.getKind() == Homework.Kind.TEST ? "provet" : "inlämning")
           .append(": ").append(h.getDueDate()).append('\n');
        ask.append("Vad som ingår: ").append(h.getDescription() == null ? "(ej angivet)" : h.getDescription()).append('\n');
        if (!h.getSteps().isEmpty()) {
            ask.append("Delsteg/avsnitt: ").append(String.join(" | ", h.getSteps())).append('\n');
        }
        appendReadingTimes(ask, h);
        ask.append("Vikt: ").append(h.weightOrDefault()).append(" % (hur viktigt föräldern tycker att det här är; 50 % = normalt)\n");
        ask.append("Kortlek finns: ").append(h.getDeckId() != null ? "ja" : "nej").append('\n');
        ask.append("Max minuter per dag (allt plugg den dagen, även andra läxor): ").append(maxMinutesPerDay()).append('\n');
        Crunch cr = crunch(h, days, done);
        if (cr.active()) {
            int need = cr.need(), room = cr.room();
            {
                ask.append("ONT OM TID: provet behöver ca ").append(need).append(" min men bara ca ").append(room)
                   .append(" min ryms under max. Planera ändå ca ").append(need).append(" min: de sista ")
                   .append(CRUNCH_DAYS).append(" pluggdagarna får gå upp till ").append(crunchMinutesPerDay())
                   .append(" min (allt plugg den dagen), med upp till fyra moment per dag för provet. ")
                   .append("Ingen buffert de dagarna.\n");

            }
        }
        var st = students.current();
        ask.append("Elevens pluggtid: ").append(st.getStudyCue().isBlank() ? "" : st.getStudyCue() + ", ")
                .append("ca ").append(st.studyTimeOrDefault()).append('\n');
        ask.append("Dagar att använda: ");
        days.forEach(d -> ask.append(d).append(" (").append(DAY_LABEL.format(d)).append("), "));
        ask.append('\n');
        if (!days.isEmpty()) {
            java.util.Map<LocalDate, Integer> busy = busyMinutes(h, days);
            if (!busy.isEmpty()) {
                ask.append("Redan planerat för andra läxor (räknas in i max per dag): ");
                busy.forEach((d, m) -> ask.append(d).append(": ").append(m).append(" min, "));
                ask.append('\n');
            }
        }
        if (!done.isEmpty()) {
            ask.append("Redan gjort: ");
            done.forEach(d -> ask.append(d.getTask()).append("; "));
            ask.append('\n');
        }

        ask.append("Pepp-ton: ").append(cheerToneText(st.cheerToneOrDefault())).append('\n');
        ObjectNode req = claude.newRequest(props.anthropic().planning(), prompts.studyPlan());
        ObjectNode msg = req.putArray("messages").addObject();
        msg.put("role", "user");
        msg.put("content", ask.toString());
        return JsonExtract.parse(claude.create(req, "planning").text(), mapper, GeneratedPlan.class);
    }

    /** Finns det något att planera: "vad som ingår", delsteg eller inläst material med text. */
    boolean hasContent(Homework h) {
        if (h.getDescription() != null && !h.getDescription().isBlank()) {
            return true;
        }
        if (h.getSteps() != null && !h.getSteps().isEmpty()) {
            return true;
        }
        return materials != null && h.getId() != null && materials.findByHomeworkIdOrderByCreatedAtAsc(h.getId()).stream()
                .anyMatch(m -> m.getText() != null && !m.getText().isBlank());
    }

    /** Ord per minut i uppläsningen (Pluggis röst läser ungefär så fort). */
    static final int WORDS_PER_MINUTE = 140;

    /** Uppläsningstid i minuter per boksida (tryckt sidnummer). Tom om inga sidnummer är kända. */
    java.util.SortedMap<Integer, Double> pageMinutes(Homework h) {
        java.util.SortedMap<Integer, Double> out = new java.util.TreeMap<>();
        if (materials == null || h.getId() == null) {
            return out;
        }
        for (var m : materials.findByHomeworkIdOrderByCreatedAtAsc(h.getId())) {
            if (m.getBookPage() != null && m.getText() != null && !m.getText().isBlank()) {
                // Ett uppslag (182–183): tiden delas lika på sidorna
                int to = m.getBookPageTo() != null ? m.getBookPageTo() : m.getBookPage();
                double each = words(m.getText()) / (double) WORDS_PER_MINUTE / (to - m.getBookPage() + 1);
                for (int p = m.getBookPage(); p <= to; p++) {
                    out.merge(p, each, Double::sum);
                }
            }
        }
        return out;
    }

    private static int words(String text) {
        String t = text.trim();
        return t.isEmpty() ? 0 : t.split("\\s+").length;
    }

    /** Berättar för Claude hur lång tid sidorna tar att läsa upp, så att varje läsmoment får lagom många sidor. */
    private void appendReadingTimes(StringBuilder ask, Homework h) {
        if (materials == null || h.getId() == null) {
            return;
        }
        var pages = pageMinutes(h);
        double unpaged = materials.findByHomeworkIdOrderByCreatedAtAsc(h.getId()).stream()
                .filter(m -> m.getBookPage() == null && m.getText() != null && !m.getText().isBlank())
                .mapToDouble(m -> words(m.getText()) / (double) WORDS_PER_MINUTE).sum();
        if (pages.isEmpty() && unpaged == 0) {
            return;
        }
        ask.append("Inläst material och uppläsningstid (ca ").append(WORDS_PER_MINUTE).append(" ord/min): ");
        pages.forEach((p, min) -> ask.append("s. ").append(p).append(": ").append(roundHalf(min)).append(" min, "));
        if (unpaged > 0) {
            ask.append("material där sidnumret inte syns: ").append(roundHalf(unpaged)).append(" min, ");
        }
        double total = pages.values().stream().mapToDouble(Double::doubleValue).sum() + unpaged;
        ask.append("totalt ").append(roundHalf(total)).append(" min\n");
    }

    private static String roundHalf(double min) {
        double r = Math.max(0.5, Math.round(min * 2) / 2.0);
        return r == Math.floor(r) ? String.valueOf((int) r) : String.valueOf(r).replace('.', ',');
    }

    private static final java.util.regex.Pattern PAGES = java.util.regex.Pattern.compile(
            "(?i)(?:\\bs\\.|\\bsid\\.?|\\bsidan|\\bsidorna|\\bläs|\\bpp?\\.|\\bpages?|\\bread)\\s*(\\d+)"
                    + "(?:\\s*(?:[-–]|till|och|to|and)\\s*(\\d+))?");

    /** Sidorna i ett läsmoment ("Läs s. 40–45" → 40, 45). Null om texten inte nämner sidor. */
    static int[] pagesIn(String task) {
        var m = PAGES.matcher(task == null ? "" : task);
        if (!m.find()) {
            return null;
        }
        int from = Integer.parseInt(m.group(1));
        int to = m.group(2) != null ? Integer.parseInt(m.group(2)) : from;
        return to >= from ? new int[]{from, to} : new int[]{from, from};
    }

    /**
     * Läsmoment får minuter efter hur lång tid sidorna tar att läsa upp (plus lite marginal), men minst
     * MIN_ITEM_MINUTES och högst 30. Moment utan kända sidor lämnas som de är.
     */
    static List<PlanDays.Draft> readingMinutes(List<PlanDays.Draft> drafts, java.util.SortedMap<Integer, Double> pageMinutes) {
        if (pageMinutes.isEmpty()) {
            return drafts;
        }
        List<PlanDays.Draft> out = new ArrayList<>();
        for (PlanDays.Draft d : drafts) {
            int[] pages = d.type() == PlanItem.Type.READ ? pagesIn(d.task()) : null;
            double sum = 0;
            boolean known = false;
            if (pages != null) {
                for (var e : pageMinutes.subMap(pages[0], pages[1] + 1).entrySet()) {
                    sum += e.getValue();
                    known = true;
                }
            }
            if (!known) {
                out.add(d);
                continue;
            }
            int minutes = (int) Math.ceil(sum * 1.25 + 2);   // tid att komma igång och stanna upp lite
            minutes = Math.max(MIN_ITEM_MINUTES, Math.min(30, minutes));
            out.add(new PlanDays.Draft(d.date(), d.task(), minutes, d.type()));
        }
        return out;
    }

    /** Andra läxors ogjorda moment per dag – räknas in i dagens max. */
    private java.util.Map<LocalDate, Integer> busyMinutes(Homework h, List<LocalDate> days) {
        java.util.Map<LocalDate, Integer> busy = new java.util.TreeMap<>();
        if (days.isEmpty()) {
            return busy;
        }
        for (PlanItem other : repo.findByPlanDateBetweenOrderByPlanDateAscIdAsc(days.get(0), days.get(days.size() - 1))) {
            // utfyllnad räknas inte: den görs om efter planeringen så att dagen blir lagom full
            if (!other.getHomeworkId().equals(h.getId()) && !other.isDone() && !other.isFiller()) {
                busy.merge(other.getPlanDate(), other.getMinutes(), Integer::sum);
            }
        }
        return busy;
    }

    /** Släpp bara igenom moment på tillåtna dagar, med rimlig längd och känd typ. */
    static List<PlanDays.Draft> validate(GeneratedPlan plan, List<LocalDate> days) {
        Set<LocalDate> allowed = new HashSet<>(days);
        List<PlanDays.Draft> out = new ArrayList<>();
        if (plan == null || plan.items() == null) {
            return out;
        }
        for (GeneratedItem g : plan.items()) {
            if (g.task() == null || g.task().isBlank() || g.date() == null) {
                continue;
            }
            LocalDate date;
            try {
                date = LocalDate.parse(g.date().trim());
            } catch (DateTimeParseException e) {
                continue;
            }
            if (!allowed.contains(date)) {
                continue;
            }
            if (SKIM_ONLY.matcher(g.task()).find()) {
                continue; // "läs bara rubrikerna" ger ingenting
            }
            int minutes = g.minutes() == null ? MIN_ITEM_MINUTES : Math.max(MIN_ITEM_MINUTES, Math.min(30, g.minutes()));
            if (isMockExam(g.task())) {
                minutes = EXAM_MINUTES;   // testprovet tar ungefär fem minuter, vad Claude än skrev
            }
            // "Lyssna med frågor: …" är alltid ett läsmoment (ger lyssna-knapparna), vilken typ Claude än satte
            PlanItem.Type type = g.task().trim().toLowerCase(Locale.ROOT).startsWith("lyssna") ? PlanItem.Type.READ : type(g.type());
            out.add(new PlanDays.Draft(date, g.task().trim(), minutes, type));
        }
        return out;
    }

    /** Ett testprov i Pluggis tar ungefär så här länge. */
    static final int EXAM_MINUTES = 5;

    static boolean isMockExam(String task) {
        return task != null && task.toLowerCase(Locale.ROOT).contains("testprov");
    }

    /** Kortaste moment i en plan – kortare pass blir för små för att komma någonstans. */
    public static final int MIN_ITEM_MINUTES = 15;
    private static final java.util.regex.Pattern SKIM_ONLY = java.util.regex.Pattern.compile(
            "(?i)(bara|endast|skumma)\\s+(igenom\\s+)?(rubrik|bild|sidorna)|läs\\s+(bara\\s+)?rubrikerna"
                    + "|(only|just|skim)\\s+(through\\s+)?(the\\s+)?(headings|pictures)|read\\s+(only\\s+)?the\\s+headings");

    private static PlanItem.Type type(String raw) {
        if (raw == null) {
            return PlanItem.Type.OTHER;
        }
        try {
            return PlanItem.Type.valueOf(raw.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            return PlanItem.Type.OTHER;
        }
    }

    private static List<String> remainingSteps(Homework h, List<PlanItem> done) {
        Set<String> doneTasks = new HashSet<>();
        done.forEach(d -> doneTasks.add(d.getTask()));
        return h.getSteps().stream().filter(s -> !doneTasks.contains(s)).toList();
    }

    private LocalDate todayDate() {
        return LocalDate.now(props.zone());
    }
}
