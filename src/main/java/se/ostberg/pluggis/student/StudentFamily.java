package se.ostberg.pluggis.student;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Vilken familj en elev hör till, utan databasanrop – Claude-anropen och rösten väljer familjens nycklar med den.
 * Fylls av {@link StudentService} när elever läses in och sparas.
 */
public final class StudentFamily {

    private static final Map<Long, Long> BY_STUDENT = new ConcurrentHashMap<>();
    /** Inloggad förälders familj under ett anrop (sätts av API-filtret). */
    private static final ThreadLocal<Long> CURRENT = new ThreadLocal<>();
    private static volatile Long ownerFamily;

    private StudentFamily() {
    }

    static void remember(Student s) {
        if (s != null && s.getId() != null && s.getFamilyId() != null) {
            BY_STUDENT.put(s.getId(), s.getFamilyId());
        }
    }

    static void forget(Long id) {
        if (id != null) {
            BY_STUDENT.remove(id);
        }
    }

    /** Ägarens familj (satt vid start). */
    public static void setOwner(Long familyId) {
        ownerFamily = familyId;
    }

    public static Long owner() {
        return ownerFamily;
    }

    public static void setCurrent(Long familyId) {
        if (familyId == null) {
            CURRENT.remove();
        } else {
            CURRENT.set(familyId);
        }
    }

    public static void clearCurrent() {
        CURRENT.remove();
    }

    /** Familjen anropet gäller: förälderns, annars aktuell elevs (elevkod, Tab5, schemalagda jobb). */
    public static Long current() {
        Long f = CURRENT.get();
        return f != null ? f : of(StudentContext.currentOrDefault());
    }

    /** Gäller anropet ägarens familj? */
    public static boolean currentIsOwner() {
        Long f = current();
        return f != null && f.equals(ownerFamily);
    }

    /** Elevens familj; okänd elev räknas till ägarens familj. */
    public static Long of(Long studentId) {
        if (studentId != null && studentId < 0) {
            return -1L;   // familj utan elever: ingen familj (aldrig ägarens nycklar)
        }
        Long f = studentId == null ? null : BY_STUDENT.get(studentId);
        return f != null ? f : ownerFamily;
    }
}
