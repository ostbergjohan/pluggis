package se.ostberg.pluggis.family;

import org.springframework.stereotype.Component;
import se.ostberg.pluggis.student.StudentFamily;

/**
 * Vilka nycklar ett anrop till Claude eller Azure ska använda: aktuell familjs egna (inlagda i admin).
 * Ägarens familj får dessutom använda .env-nycklarna och Claude Code-abonnemanget som reserv.
 */
@Component
public class FamilyKeys {

    private final FamilyService families;

    public FamilyKeys(FamilyService families) {
        this.families = families;
    }

    /** Gäller anropet ägarens familj (eller inget särskilt, t.ex. vid start)? */
    public boolean owner() {
        Long f = StudentFamily.current();
        return f == null || f.equals(StudentFamily.owner());
    }

    /** Familjens egen Claude-nyckel, eller null. */
    public String claude() {
        return families.claudeKey(StudentFamily.current());
    }

    public String azureKey() {
        return families.azureKey(StudentFamily.current());
    }

    public String azureRegion() {
        return families.azureRegion(StudentFamily.current());
    }

    /** Familjens Google-tjänstekonto (JSON), eller null. */
    public String google() {
        return families.googleKey(StudentFamily.current());
    }

    /** Nyckel för cacher per familj (0 = ingen särskild). */
    public static long familyKey() {
        Long f = StudentFamily.current();
        return f == null ? 0L : f;
    }

    public static IllegalStateException noClaudeKey() {
        return new IllegalStateException("Familjen har ingen Claude-nyckel än – en förälder lägger in den i admin "
                + "under Inställningar → Familj.");
    }
}
