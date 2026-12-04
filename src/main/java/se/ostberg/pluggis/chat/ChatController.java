package se.ostberg.pluggis.chat;

import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.Map;

/** Elevlänken. {@code /me} nås med elevens token, resten bara med föräldrarnas. */
@RestController
@RequestMapping("/api/chat")
public class ChatController {

    private static final String DEFAULT_DEVICE = "tab5-1";

    private final ChatAccess access;
    private final se.ostberg.pluggis.settings.StudentProfile student;
    private final se.ostberg.pluggis.speech.SpeechClient speech;
    private final se.ostberg.pluggis.student.StudentService students;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    @org.springframework.context.annotation.Lazy
    private se.ostberg.pluggis.planning.PlanningService planning;

    public ChatController(ChatAccess access, se.ostberg.pluggis.settings.StudentProfile student,
                          se.ostberg.pluggis.speech.SpeechClient speech, se.ostberg.pluggis.student.StudentService students) {
        this.students = students;
        this.access = access;
        this.student = student;
        this.speech = speech;
    }

    /** Fingeravtryck av chattens filer – ändras när en ny version byggs, så telefonen vet att den ska ladda om. */
    static final String UI_VERSION = uiVersion("chat.html", "chat.js", "chat.css", "subjects.js");
    /** Föräldravyns version: hemskärmsappen laddar om sig själv när den ändrats. */
    static final String ADMIN_VERSION = uiVersion("admin.html", "app.js", "app.css", "i18n.js", "i18n-admin.js", "i18n-chat.js", "subjects.js");

    private static String uiVersion(String... files) {
        try {
            var md = java.security.MessageDigest.getInstance("SHA-256");
            for (String f : files) {
                try (var in = ChatController.class.getResourceAsStream("/static/" + f)) {
                    if (in != null) {
                        md.update(in.readAllBytes());
                    }
                }
            }
            return java.util.HexFormat.of().formatHex(md.digest()).substring(0, 12);
        } catch (Exception e) {
            return String.valueOf(System.currentTimeMillis());
        }
    }

    /** Vad elevchatten behöver veta vid start. */
    @GetMapping("/me")
    public Map<String, Object> me() {
        var me = students.current();
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("deviceId", me.getDeviceId());
        m.put("name", me.getName());
        m.put("studentId", me.getId());
        m.put("serverVoice", speech.ttsEnabled());
        m.put("pointsEnabled", me.isPointsEnabled());
        m.put("version", UI_VERSION);
        m.put("adminVersion", ADMIN_VERSION);
        m.put("language", me.getLanguage());
        m.put("practiceCount", me.getPracticeCount());   // antal frågor som standard (föräldern väljer)
        m.put("examCount", me.getExamCount());
        m.put("readChoices", me.isReadChoices());
        m.put("listenSkip", me.isListenSkip());   // Lyssna med frågor: får eleven hoppa över frågorna   // läs upp svarsalternativen (föräldern väljer)
        // Pluggtid och pluggdagar: Tab5 vaknar strax före påminnelsen när den sover på batteri
        m.put("studyTime", me.studyTimeOrDefault().toString());
        if (planning != null) {
            m.put("studyDays", planning.studyDays().stream().map(d -> d.getValue()).sorted().toList());
        }
        return m;
    }

    @GetMapping("/link")
    public Map<String, Object> link() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("enabled", access.token().isPresent());
        access.token().ifPresent(t -> m.put("path", "/elev#t=" + t));
        m.put("deviceId", access.deviceId(DEFAULT_DEVICE));
        return m;
    }

    /** Skapar (eller byter) elevlänken. */
    @PostMapping("/link")
    public Map<String, Object> rotate() {
        access.rotate();
        return link();
    }

    @PutMapping("/link")
    public Map<String, Object> settings(@RequestBody Map<String, String> body) {
        if (body.containsKey("deviceId")) {
            access.setDeviceId(body.get("deviceId"));
        }
        return link();
    }

    @DeleteMapping("/link")
    public Map<String, Object> disable() {
        access.disable();
        return link();
    }
}
