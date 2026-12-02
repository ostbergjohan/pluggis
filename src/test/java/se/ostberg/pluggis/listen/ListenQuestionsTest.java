package se.ostberg.pluggis.listen;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class ListenQuestionsTest {

    @Test
    void keepsTwoPerChunkWithTheAnswerAmongTheChoices() {
        var g = new ListenQuestions.Generated(List.of(
                new ListenQuestions.Item("a1", "Vad behöver växter för att göra socker?", "Ljus, vatten och koldioxid",
                        List.of("Jord och salt", "Mörker och kväve")),
                new ListenQuestions.Item("a1", "Vad heter det gröna färgämnet?", "Klorofyll", List.of("Glukos", "klorofyll")),
                new ListenQuestions.Item("a1", "En tredje fråga", "x", List.of("y")),                 // högst två per avsnitt
                new ListenQuestions.Item("zz", "Okänt avsnitt", "x", List.of("y")),                    // inte bland avsnitten
                new ListenQuestions.Item("a2", "Utan alternativ", "svar", List.of()),                  // går inte att trycka på
                new ListenQuestions.Item("a2", "Var sker fotosyntesen?", "I kloroplasterna", List.of("I cellkärnan"))));

        Map<String, List<ListenQuestions.Question>> out = ListenQuestions.toQuestions(g, List.of("a1", "a2"));

        assertThat(out.get("a1")).hasSize(2);
        assertThat(out.get("a1").get(0).choices()).hasSize(3).contains("Ljus, vatten och koldioxid");
        // dubbletten av rätt svar ("klorofyll") tas bort
        assertThat(out.get("a1").get(1).choices()).containsExactlyInAnyOrder("Klorofyll", "Glukos");
        assertThat(out.get("a2")).extracting(ListenQuestions.Question::question).containsExactly("Var sker fotosyntesen?");
        assertThat(out).doesNotContainKey("zz");
    }

    @Test
    void emptyAnswerGivesNoQuestions() {
        assertThat(ListenQuestions.toQuestions(null, List.of("a1"))).isEmpty();
        assertThat(ListenQuestions.toQuestions(new ListenQuestions.Generated(null), List.of("a1"))).isEmpty();
    }

    @Test
    void perPauseCanBeOneOrThree() {
        var items = List.of(new ListenQuestions.Item("a1", "F1", "s1", List.of("x1")),
                new ListenQuestions.Item("a1", "F2", "s2", List.of("x2")),
                new ListenQuestions.Item("a1", "F3", "s3", List.of("x3")));
        var g = new ListenQuestions.Generated(items);
        assertThat(ListenQuestions.toQuestions(g, List.of("a1"), 1).get("a1")).hasSize(1);
        assertThat(ListenQuestions.toQuestions(g, List.of("a1"), 3).get("a1")).hasSize(3);
    }
}
