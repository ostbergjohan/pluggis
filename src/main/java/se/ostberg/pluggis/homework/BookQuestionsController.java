package se.ostberg.pluggis.homework;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/** Bokens egna frågor i en läxas material – appen visar övningen "Bokens frågor" bara när det finns några. */
@RestController
public class BookQuestionsController {

    private final MaterialService materials;
    private final HomeworkService homework;

    public BookQuestionsController(MaterialService materials, HomeworkService homework) {
        this.materials = materials;
        this.homework = homework;
    }

    @GetMapping("/api/homework/{id}/book-questions")
    public ResponseEntity<?> list(@PathVariable long id) {
        if (homework.get(id).isEmpty()) {
            return ResponseEntity.notFound().build();
        }
        return ResponseEntity.ok(Map.of("questions", materials.bookQuestions(id)));
    }
}
