package se.ostberg.pluggis.listen;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import se.ostberg.pluggis.claude.SubscriptionLimit;
import se.ostberg.pluggis.homework.HomeworkService;
import se.ostberg.pluggis.stats.StatsService;

import java.util.List;
import java.util.Map;

/** Lyssna med frågor: frågor per avsnitt, och elevens svar (fel hamnar i "svårt just nu"). */
@RestController
@RequestMapping("/api/homework/{id}")
public class ListenController {

    private static final Logger log = LoggerFactory.getLogger(ListenController.class);

    private final ListenQuestions questions;
    private final HomeworkService homework;
    private final StatsService stats;
    private final se.ostberg.pluggis.student.StudentService students;

    public ListenController(ListenQuestions questions, HomeworkService homework, StatsService stats,
                            se.ostberg.pluggis.student.StudentService students) {
        this.questions = questions;
        this.homework = homework;
        this.stats = stats;
        this.students = students;
    }

    public record QuestionsRequest(List<ListenQuestions.Chunk> chunks) {
    }

    public record AnswerRequest(String question, String answer, Boolean correct) {
    }

    @PostMapping("/listen-questions")
    public ResponseEntity<?> questions(@PathVariable long id, @RequestBody QuestionsRequest body) {
        var h = homework.get(id);
        if (h.isEmpty()) {
            return ResponseEntity.notFound().build();
        }
        if (body == null || body.chunks() == null || body.chunks().isEmpty()) {
            return ResponseEntity.ok(Map.of("questions", Map.of()));
        }
        try {
            return ResponseEntity.ok(Map.of("questions", questions.generate(h.get().getTitle(), body.chunks(), students.current().listenQuestionsOrDefault())));
        } catch (RuntimeException e) {
            log.warn("Lyssna med frågor: kunde inte göra frågor: {}", e.toString());
            String limit = SubscriptionLimit.userMessage(e);
            return ResponseEntity.status(503).body(Map.of("error",
                    limit != null ? limit : "Pluggis kunde inte göra frågor just nu – uppläsningen fortsätter utan frågor"));
        }
    }

    /** Ett svar på en fråga: sparas med läxan, så att fel kommer med i "svårt just nu" och övas tills det sitter. */
    @PostMapping("/listen-answer")
    public ResponseEntity<?> answer(@PathVariable long id, @RequestBody AnswerRequest body,
                                    @RequestParam(required = false) String deviceId) {
        if (body == null || body.question() == null || body.question().isBlank() || body.correct() == null || deviceId == null) {
            return ResponseEntity.badRequest().body(Map.of("error", "fråga, svar och elev behövs"));
        }
        if (homework.get(id).isEmpty()) {
            return ResponseEntity.notFound().build();
        }
        stats.recordAnswer(deviceId, id, body.question(), body.answer(), body.correct());
        return ResponseEntity.ok(Map.of("ok", true));
    }
}
