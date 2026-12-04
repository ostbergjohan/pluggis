package se.ostberg.pluggis.student;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;

import java.time.Instant;

/**
 * En elev. Läxor, plan, material och flashkort hör till en elev (se {@link StudentContext}).
 * Pass, poäng och samtal hör till elevens enhets-id ({@link #getDeviceId()}), så Tab5 och mobilchatten
 * för samma elev delar dem.
 */
@Entity
public class Student {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    private String name;

    /** Fast kod (10 tecken, äldre 5) som eleven loggar in i elevappen och på Tab5 med. */
    @Column(unique = true, length = 10)
    private String code;

    /** Enhets-id, t.ex. Tab5:ans "tab5-1". */
    @Column(unique = true, length = 60)
    private String deviceId;

    private String tone;

    @Column(length = 700)
    private String extra;

    @Column(length = 1000)
    private String calendarUrl;

    private Boolean calendarOnlySchoolwork;

    /** Planering: högst så många minuter plugg per dag (null = standard från konfigurationen). */
    private Integer maxMinutesPerDay;

    /** Ont om tid inför prov: högst så många minuter de sista dagarna (null = 120, 0 = av). */
    private Integer crunchMinutesPerDay;

    /** Pluggtid ("då"): t.ex. "16:15". Påminnelsen kommer då, och kalenderpasset läggs då. */
    @Column(length = 5)
    private String studyTime;

    /** Om-så-plan ("när"): t.ex. "efter mellanmålet". */
    @Column(length = 80)
    private String studyCue;
    /** Poäng påslaget för eleven (null = ja). Av: poängen räknas fortfarande men visas inte och nämns inte. */
    private Boolean pointsEnabled;

    /** "sv" (standard) eller "en": coachen, appen och Tab5 på engelska. */
    @Column(length = 5)
    private String language;

    /** Google Kalender att lägga planen i (kalender-id), eller null. */
    @Column(length = 200)
    private String googleCalendarId;

    /** Planering: pluggdagar, t.ex. "MONDAY,TUESDAY,SUNDAY" (null = standard). */
    @Column(length = 80)
    private String studyDays;

    /** När pluggandet inför prov börjar: sex tal (litet/vanligt/stort prov, senast/tidigast dagar före). */
    @jakarta.persistence.Column(length = 40)
    private String planLead;

    /** Antal frågor som standard: övningar (snabbquiz, lucktext, glosförhör) och testprov – 10, 15 eller 20. */
    private Integer practiceCount;
    private Integer examCount;

    /** Läs upp svarsalternativen (A, B, C, D) i snabbquiz och testprov – av = bara frågan. */
    private Boolean readChoices;

    /** Lyssna med frågor: frågor per paus (1–3, null = 2) och om eleven får hoppa över dem (null = ja). */
    private Integer listenQuestions;
    private Boolean listenSkip;
    /** Peppen när något i planen är klart: CALM, PEPPY eller RAW (får svära lite). null = RAW. */
    @jakarta.persistence.Column(length = 10)
    private String cheerTone;

    private Instant createdAt = Instant.now();

    protected Student() {
    }

    /** Familjen eleven hör till (föräldrarnas konto). null = ägarens familj (före flera-familjer-stödet). */
    private Long familyId;

    public Long getFamilyId() { return familyId; }
    public void setFamilyId(Long familyId) { this.familyId = familyId; }

    public Student(String name, String deviceId, String code) {
        this.name = name;
        this.deviceId = deviceId;
        this.code = code;
    }

    public Long getId() { return id; }
    public String getName() { return name == null ? "" : name; }
    public String getCode() { return code; }
    public String getDeviceId() { return deviceId; }
    public String getTone() { return tone; }
    public String getExtra() { return extra == null ? "" : extra; }
    public String getCalendarUrl() { return calendarUrl; }
    public boolean isCalendarOnlySchoolwork() { return calendarOnlySchoolwork == null || calendarOnlySchoolwork; }
    public Instant getCreatedAt() { return createdAt; }

    /** Nyckeln i databasens student_key-kolumner. */
    public String key() {
        return String.valueOf(id);
    }

    public void setName(String name) { this.name = name; }
    public void setCode(String code) { this.code = code; }
    public void setDeviceId(String deviceId) { this.deviceId = deviceId; }
    public void setTone(String tone) { this.tone = tone; }
    public void setExtra(String extra) { this.extra = extra; }
    public void setCalendarUrl(String calendarUrl) { this.calendarUrl = calendarUrl; }
    public void setCalendarOnlySchoolwork(boolean only) { this.calendarOnlySchoolwork = only; }
    public java.time.LocalTime studyTimeOrDefault() {
        try {
            return studyTime == null || studyTime.isBlank() ? java.time.LocalTime.of(16, 30) : java.time.LocalTime.parse(studyTime);
        } catch (java.time.format.DateTimeParseException e) {
            return java.time.LocalTime.of(16, 30);
        }
    }
    public String getStudyTime() { return studyTime; }
    public void setStudyTime(String t) { this.studyTime = t; }
    public String getStudyCue() { return studyCue == null ? "" : studyCue; }
    public void setStudyCue(String c) { this.studyCue = c; }
    public boolean isPointsEnabled() { return !Boolean.FALSE.equals(pointsEnabled); }
    public String getLanguage() { return StudentLanguage.normalize(language); }
    public void setLanguage(String lang) { this.language = StudentLanguage.normalize(lang); }
    public void setPointsEnabled(boolean on) { this.pointsEnabled = on; }
    public String getGoogleCalendarId() { return googleCalendarId; }
    public void setGoogleCalendarId(String id) { this.googleCalendarId = id; }
    public Integer getMaxMinutesPerDay() { return maxMinutesPerDay; }
    public void setMaxMinutesPerDay(Integer m) { this.maxMinutesPerDay = m; }
    public Integer getCrunchMinutesPerDay() { return crunchMinutesPerDay; }
    public void setCrunchMinutesPerDay(Integer m) { this.crunchMinutesPerDay = m; }
    public String getStudyDays() { return studyDays; }
    public String getPlanLead() { return planLead; }
    public void setPlanLead(String planLead) { this.planLead = planLead; }

    /** Tillåtna antal frågor. */
    public static final java.util.List<Integer> COUNTS = java.util.List.of(10, 15, 20);

    public boolean isReadChoices() { return readChoices == null || readChoices; }
    public void setReadChoices(boolean on) { this.readChoices = on; }
    public int listenQuestionsOrDefault() { return listenQuestions == null ? 2 : Math.max(1, Math.min(3, listenQuestions)); }
    public void setListenQuestions(Integer n) { this.listenQuestions = n; }
    public boolean isListenSkip() { return listenSkip == null || listenSkip; }
    public void setListenSkip(boolean on) { this.listenSkip = on; }
    public static final java.util.List<String> CHEER_TONES = java.util.List.of("CALM", "PEPPY", "RAW");
    public String cheerToneOrDefault() { return cheerTone != null && CHEER_TONES.contains(cheerTone) ? cheerTone : "RAW"; }
    public void setCheerTone(String t) { this.cheerTone = t != null && CHEER_TONES.contains(t) ? t : null; }

    public int getPracticeCount() { return practiceCount == null ? 10 : practiceCount; }
    public int getExamCount() { return examCount == null ? 10 : examCount; }
    public void setPracticeCount(int n) { this.practiceCount = count(n); }
    public void setExamCount(int n) { this.examCount = count(n); }

    /** Närmaste tillåtna antal (10, 15 eller 20). */
    public static int count(int n) {
        return n <= 12 ? 10 : n <= 17 ? 15 : 20;
    }
    public void setStudyDays(String days) { this.studyDays = days; }
}
