package se.ostberg.pluggis.settings;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/** Elevens namn och coachens ton (föräldravyn → Inställningar). */
@RestController
@RequestMapping("/api/student")
public class StudentController {

    public record Update(String name, String tone, String extra, Integer maxMinutesPerDay, java.util.List<String> studyDays,
                         String studyTime, String studyCue, Boolean pointsEnabled, String language,
                         java.util.List<Integer> planLead, Integer practiceCount, Integer examCount,
                         Boolean readChoices, Integer crunchMinutesPerDay, Integer listenQuestions, Boolean listenSkip,
                         String cheerTone) {
    }

    private final StudentProfile profile;
    private final se.ostberg.pluggis.planning.PlanningService planning;
    private final se.ostberg.pluggis.student.StudentService students;

    private final org.springframework.context.ApplicationEventPublisher events;

    public StudentController(StudentProfile profile, se.ostberg.pluggis.planning.PlanningService planning,
                             se.ostberg.pluggis.student.StudentService students,
                             org.springframework.context.ApplicationEventPublisher events) {
        this.events = events;
        this.profile = profile;
        this.planning = planning;
        this.students = students;
    }

    @GetMapping
    public Map<String, Object> get() {
        Map<String, Object> m = new java.util.LinkedHashMap<>();
        m.put("name", profile.name());
        m.put("tone", profile.tone());
        m.put("extra", profile.extra());
        m.put("tones", StudentProfile.TONES.values());
        m.put("maxMinutesPerDay", planning.maxMinutesPerDay());
        m.put("crunchMinutesPerDay", planning.crunchMinutesPerDay());
        m.put("studyDays", planning.studyDays().stream().sorted().map(Enum::name).toList());
        m.put("planLead", planning.planLead().toList());
        m.put("practiceCount", students.current().getPracticeCount());
        m.put("examCount", students.current().getExamCount());
        m.put("readChoices", students.current().isReadChoices());
        m.put("listenQuestions", students.current().listenQuestionsOrDefault());
        m.put("listenSkip", students.current().isListenSkip());
        m.put("cheerTone", students.current().cheerToneOrDefault());
        m.put("counts", se.ostberg.pluggis.student.Student.COUNTS);
        m.put("planLeadDefaults", se.ostberg.pluggis.planning.PlanStart.Lead.defaults().toList());
        var st = students.current();
        m.put("studyTime", st.studyTimeOrDefault().toString());
        m.put("studyCue", st.getStudyCue());
        m.put("pointsEnabled", st.isPointsEnabled());
        m.put("language", st.getLanguage());
        return m;
    }

    @PutMapping
    public Map<String, Object> put(@RequestBody Update body) {
        profile.update(body.name(), body.tone(), body.extra());
        if (body.pointsEnabled() != null || body.language() != null) {
            var s = students.current();
            if (body.pointsEnabled() != null) {
                s.setPointsEnabled(body.pointsEnabled());
            }
            if (body.language() != null) {
                s.setLanguage(body.language());
            }
            students.save(s);
        }
        if (body.studyTime() != null || body.studyCue() != null) {
            var s = students.current();
            if (body.studyTime() != null) {
                try {
                    s.setStudyTime(java.time.LocalTime.parse(body.studyTime().trim()).withSecond(0).toString());
                } catch (java.time.format.DateTimeParseException e) {
                    throw new IllegalArgumentException("Pluggtiden ska vara HH:MM, t.ex. 16:15");
                }
            }
            if (body.studyCue() != null) {
                String c = body.studyCue().replaceAll("\\s+", " ").trim();
                s.setStudyCue(c.length() > 80 ? c.substring(0, 80) : c);
            }
            students.save(s);
            // Ny pluggtid → passen i Google Kalender flyttas
            events.publishEvent(new se.ostberg.pluggis.planning.PlanningService.PlanChanged(s.getId()));
        }
        if (body.listenQuestions() != null || body.listenSkip() != null) {
            var s = students.current();
            if (body.listenQuestions() != null) s.setListenQuestions(Math.max(1, Math.min(3, body.listenQuestions())));
            if (body.listenSkip() != null) s.setListenSkip(body.listenSkip());
            students.save(s);
        }
        if (body.cheerTone() != null) {
            var s = students.current();
            s.setCheerTone(body.cheerTone());   // gäller från nästa plan (peppen skrivs när planen görs)
            students.save(s);
        }
        if (body.readChoices() != null) {
            var s = students.current();
            s.setReadChoices(body.readChoices());
            students.save(s);
        }
        if (body.practiceCount() != null || body.examCount() != null) {
            var s = students.current();
            if (body.practiceCount() != null) s.setPracticeCount(body.practiceCount());
            if (body.examCount() != null) s.setExamCount(body.examCount());
            students.save(s);
        }
        if (body.planLead() != null) {
            var s = students.current();
            s.setPlanLead(se.ostberg.pluggis.planning.PlanStart.Lead.of(body.planLead()).format());
            students.save(s);
        }
        if (body.crunchMinutesPerDay() != null) {
            var s = students.current();
            s.setCrunchMinutesPerDay(Math.max(0, Math.min(240, body.crunchMinutesPerDay())));
            students.save(s);
        }
        if (body.maxMinutesPerDay() != null || body.studyDays() != null) {
            var s = students.current();
            if (body.maxMinutesPerDay() != null) {
                s.setMaxMinutesPerDay(Math.max(10, Math.min(240, body.maxMinutesPerDay())));
            }
            if (body.studyDays() != null) {
                var days = body.studyDays().stream().map(d -> {
                    try {
                        return java.time.DayOfWeek.valueOf(d.trim().toUpperCase(java.util.Locale.ROOT));
                    } catch (IllegalArgumentException e) {
                        return null;
                    }
                }).filter(java.util.Objects::nonNull).distinct().sorted().map(Enum::name).toList();
                if (days.isEmpty()) {
                    throw new IllegalArgumentException("Välj minst en pluggdag");
                }
                s.setStudyDays(String.join(",", days));
            }
            students.save(s);
        }
        return get();
    }

    @org.springframework.web.bind.annotation.ExceptionHandler(IllegalArgumentException.class)
    public org.springframework.http.ResponseEntity<Map<String, String>> bad(IllegalArgumentException e) {
        return org.springframework.http.ResponseEntity.badRequest().body(Map.of("error", e.getMessage()));
    }
}
