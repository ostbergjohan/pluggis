package se.ostberg.pluggis.homework;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class BookQuestionsTest {

    @Test
    void readsTheBooksOwnQuestionsPerFile() throws Exception {
        String json = """
                {"summary": "Ljus", "book_questions": [
                  {"file": 2, "question": "Vad är en ljuskälla?"},
                  {"file": 2, "question": "Varför ser vi månen?"}]}
                """;
        var r = new ObjectMapper().readValue(json, MaterialService.Reading.class);
        assertThat(r.bookQuestions()).extracting(MaterialService.BookQuestion::file).containsExactly(2, 2);
    }

    @Test
    void emptyMeansReadButNoQuestions() {
        Material m = new Material(1L, "s.jpg", "IMAGE", null, "text");
        assertThat(m.getBookQuestionsRaw()).isNull();          // inte läst än
        m.setBookQuestions(List.of());
        assertThat(m.getBookQuestionsRaw()).isEmpty();         // läst, inga frågor
        assertThat(m.getBookQuestions()).isEmpty();
        m.setBookQuestions(List.of("Vad är ljus?\n", " Hur snabbt går ljuset? "));
        assertThat(m.getBookQuestions()).containsExactly("Vad är ljus?", "Hur snabbt går ljuset?");
    }
}
