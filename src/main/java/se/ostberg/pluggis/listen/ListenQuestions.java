package se.ostberg.pluggis.listen;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import se.ostberg.pluggis.claude.ClaudeClient;
import se.ostberg.pluggis.config.PluggisProperties;
import se.ostberg.pluggis.support.JsonExtract;
import se.ostberg.pluggis.support.Prompts;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * "Lyssna med frågor": två korta frågor efter varje avsnitt av uppläsningen. Frågorna för alla avsnitt görs i ETT
 * anrop när uppläsningen startar, så att det inte blir någon väntan mellan avsnitten.
 *
 * <p>Bakgrund: korta frågor insprängda i det man lyssnar på minskar att tankarna glider iväg och gör att man
 * minns mer (Szpunar m.fl. 2013).
 */
@Service
public class ListenQuestions {

    private static final Logger log = LoggerFactory.getLogger(ListenQuestions.class);

    /** Högst så många avsnitt per anrop, och så många tecken per avsnitt. */
    static final int MAX_CHUNKS = 12;
    static final int MAX_CHARS = 3000;

    private final ClaudeClient claude;
    private final Prompts prompts;
    private final PluggisProperties props;
    private final ObjectMapper mapper;

    public ListenQuestions(ClaudeClient claude, Prompts prompts, PluggisProperties props, ObjectMapper mapper) {
        this.claude = claude;
        this.prompts = prompts;
        this.props = props;
        this.mapper = mapper;
    }

    public record Chunk(String key, String text) {
    }

    /** En fråga: alternativen blandade, med rätt svar bland dem. */
    public record Question(String key, String question, String answer, List<String> choices) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    record Generated(List<Item> questions) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    record Item(String key, String question, String answer, List<String> options) {
    }

    /** Frågorna per avsnitt (nyckel → frågor). Avsnitt utan text eller frågor saknas i svaret. */
    public Map<String, List<Question>> generate(String title, List<Chunk> chunks) {
        return generate(title, chunks, 2);
    }

    /** Med {@code perChunk} frågor per avsnitt (1–3, föräldern väljer). */
    public Map<String, List<Question>> generate(String title, List<Chunk> chunks, int perChunk) {
        int per = Math.max(1, Math.min(3, perChunk));
        List<Chunk> use = chunks.stream()
                .filter(c -> c.key() != null && c.text() != null && !c.text().isBlank())
                .limit(MAX_CHUNKS)
                .toList();
        if (use.isEmpty()) {
            return Map.of();
        }
        StringBuilder ask = new StringBuilder("Läxa: ").append(title == null ? "" : title)
                .append("\nGör ").append(per).append(per == 1 ? " fråga" : " frågor").append(" per avsnitt.\n");
        for (Chunk c : use) {
            String t = c.text().strip();
            ask.append("\n--- avsnitt ").append(c.key()).append(" ---\n")
                    .append(t.length() > MAX_CHARS ? t.substring(0, MAX_CHARS) : t).append('\n');
        }
        ObjectNode req = claude.newRequest(props.anthropic().flashcards(), prompts.listenQuestions());
        ObjectNode msg = req.putArray("messages").addObject();
        msg.put("role", "user");
        msg.put("content", ask.toString());
        Generated g = JsonExtract.parse(claude.create(req, "listen-questions").text(), mapper, Generated.class);
        Map<String, List<Question>> out = toQuestions(g, use.stream().map(Chunk::key).toList(), per);
        log.info("Lyssna med frågor: {} avsnitt → {} frågor", use.size(), out.values().stream().mapToInt(List::size).sum());
        return out;
    }

    /** Rensar Claudes svar: bara kända avsnitt, högst två frågor per avsnitt, rätt svar bland alternativen. */
    static Map<String, List<Question>> toQuestions(Generated g, List<String> keys) {
        return toQuestions(g, keys, 2);
    }

    static Map<String, List<Question>> toQuestions(Generated g, List<String> keys, int per) {
        Map<String, List<Question>> out = new LinkedHashMap<>();
        if (g == null || g.questions() == null) {
            return out;
        }
        for (Item it : g.questions()) {
            if (it == null || it.key() == null || !keys.contains(it.key()) || blank(it.question()) || blank(it.answer())) {
                continue;
            }
            List<Question> list = out.computeIfAbsent(it.key(), k -> new ArrayList<>());
            if (list.size() >= per) {
                continue;
            }
            List<String> choices = new ArrayList<>();
            choices.add(it.answer().strip());
            if (it.options() != null) {
                for (String o : it.options()) {
                    if (!blank(o) && choices.stream().noneMatch(c -> c.equalsIgnoreCase(o.strip())) && choices.size() < 4) {
                        choices.add(o.strip());
                    }
                }
            }
            if (choices.size() < 2) {
                continue;   // en fråga utan felaktiga alternativ går inte att trycka på
            }
            java.util.Collections.shuffle(choices);
            list.add(new Question(it.key(), it.question().strip(), it.answer().strip(), choices));
        }
        return out;
    }

    private static boolean blank(String s) {
        return s == null || s.isBlank();
    }
}
