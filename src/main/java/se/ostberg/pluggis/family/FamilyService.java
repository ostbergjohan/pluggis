package se.ostberg.pluggis.family;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import se.ostberg.pluggis.settings.SettingsService;
import se.ostberg.pluggis.student.Student;
import se.ostberg.pluggis.student.StudentFamily;
import se.ostberg.pluggis.student.StudentRepository;
import se.ostberg.pluggis.student.StudentService;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * Familjer och föräldrakonton: registrering (väntar på ägarens godkännande), bekräftelse av e-post,
 * inloggning, nytt lösenord via mejl och familjens egna nycklar till Claude och Azure.
 */
@Service
@Order(2)   // efter StudentMigration (första eleven finns)
public class FamilyService implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(FamilyService.class);
    private static final Pattern EMAIL = Pattern.compile("^[^@\\s]+@[^@\\s]+\\.[^@\\s]+$");
    static final Duration VERIFY_TTL = Duration.ofDays(3);
    static final Duration RESET_TTL = Duration.ofHours(1);
    /** Högst så här många familjer kan vänta på godkännande samtidigt. */
    static final int MAX_PENDING = 20;
    /** Ägarens gamla lösenord (före flera familjer). */
    static final String OLD_PASSWORD_KEY = "admin.password";

    private final FamilyRepository families;
    private final ParentAccountRepository accounts;
    private final StudentRepository studentRepo;
    private final StudentService students;
    private final SettingsService settings;
    private final SecretBox box;
    private final MailService mail;
    private final String adminEmail;
    private final String adminPassword;

    public FamilyService(FamilyRepository families, ParentAccountRepository accounts, StudentRepository studentRepo,
                         StudentService students, SettingsService settings, SecretBox box, MailService mail,
                         @Value("${pluggis.admin-email:}") String adminEmail,
                         @Value("${pluggis.admin-password:}") String adminPassword) {
        this.families = families;
        this.accounts = accounts;
        this.studentRepo = studentRepo;
        this.students = students;
        this.settings = settings;
        this.box = box;
        this.mail = mail;
        this.adminEmail = adminEmail;
        this.adminPassword = adminPassword;
    }

    // ---- Start: ägarens familj och konto ----

    @Override
    @Transactional
    public void run(ApplicationArguments args) {
        Family owner = families.findFirstByOwnerTrue().orElseGet(() -> {
            Family f = families.save(new Family("Hemma", true));
            log.info("Skapade ägarens familj (id {})", f.getId());
            return f;
        });
        StudentFamily.setOwner(owner.getId());
        int moved = 0;
        for (Student s : studentRepo.findAllByOrderByIdAsc()) {
            if (s.getFamilyId() == null) {
                s.setFamilyId(owner.getId());
                studentRepo.save(s);
                moved++;
            }
        }
        if (moved > 0) {
            log.info("{} elev(er) kopplade till ägarens familj", moved);
        }
        students.ensureDefault();   // läser in elevernas familjer

        List<ParentAccount> ownerAccounts = accounts.findByFamilyId(owner.getId());
        String email = adminEmail == null || adminEmail.isBlank() ? "admin" : normalizeEmail(adminEmail);
        if (ownerAccounts.isEmpty()) {
            // Första gången: ägarens konto får det lösenord som redan gällde för föräldravyn
            String hash = settings.get(OLD_PASSWORD_KEY).orElse(null);
            ParentAccount a = new ParentAccount(owner.getId(), email, hash);
            a.setVerified(true);
            accounts.save(a);
            log.info("Ägarens konto: {} (samma lösenord som tidigare)", email);
            ownerAccounts = List.of(a);
        }
        // PLUGGIS_ADMIN_EMAIL satt efter att kontot skapades (då som "admin"): byt till den
        if (adminEmail != null && !adminEmail.isBlank()) {
            ParentAccount a = ownerAccounts.get(0);
            if (!email.equalsIgnoreCase(a.getEmail()) && accounts.findByEmailIgnoreCase(email).isEmpty()) {
                log.info("Ägarens e-post ändrad från {} till {} (PLUGGIS_ADMIN_EMAIL)", a.getEmail(), email);
                a.setEmail(email);
                accounts.save(a);
            }
        }
        if (adminPassword != null && !adminPassword.isBlank()) {
            ParentAccount a = ownerAccounts.get(0);
            if (!Passwords.check(adminPassword, a.getPasswordHash())) {
                a.setPasswordHash(Passwords.hash(adminPassword));
                accounts.save(a);
                log.info("Lösenord för {} satt från PLUGGIS_ADMIN_PASSWORD (raden i .env kan tas bort nu)", a.getEmail());
            }
        } else if (ownerAccounts.get(0).getPasswordHash() == null) {
            log.warn("Inget lösenord för ägarens konto – sätt PLUGGIS_ADMIN_PASSWORD i .env och starta om");
        }
    }

    public Long ownerFamilyId() {
        return StudentFamily.owner();
    }

    // ---- Konton ----

    public enum LoginResult { OK, WRONG, UNVERIFIED, PENDING, DISABLED }

    public record Login(LoginResult result, ParentAccount account) {
    }

    /** Räknas mot när kontot inte finns, så att svaret tar lika lång tid (ingen kan se vilka e-postadresser som finns). */
    private static final String DUMMY_HASH = Passwords.hash("inte-ett-riktigt-losenord");

    @Transactional
    public Login login(String email, String password) {
        Optional<ParentAccount> a = accounts.findByEmailIgnoreCase(normalizeEmail(email));
        if (a.isEmpty() || a.get().getPasswordHash() == null) {
            Passwords.check(password == null ? "" : password, DUMMY_HASH);
            return new Login(LoginResult.WRONG, null);
        }
        if (!Passwords.check(password, a.get().getPasswordHash())) {
            return new Login(LoginResult.WRONG, null);
        }
        ParentAccount acc = a.get();
        Family f = families.findById(acc.getFamilyId()).orElse(null);
        if (f == null || f.getStatus() == Family.Status.DISABLED) {
            return new Login(LoginResult.DISABLED, acc);
        }
        if (!acc.isVerified()) {
            return new Login(LoginResult.UNVERIFIED, acc);
        }
        if (f.getStatus() == Family.Status.PENDING) {
            return new Login(LoginResult.PENDING, acc);
        }
        acc.loggedIn();
        return new Login(LoginResult.OK, acc);
    }

    /** Kontot bakom en inloggning, om det fortfarande får logga in. */
    @Transactional(readOnly = true)
    public Optional<ParentAccount> activeAccount(long id, int sessionVersion) {
        return accounts.findById(id)
                .filter(a -> a.getSessionVersion() == sessionVersion && a.isVerified())
                .filter(a -> families.findById(a.getFamilyId()).map(Family::isActive).orElse(false));
    }

    @Transactional(readOnly = true)
    public Optional<ParentAccount> account(long id) {
        return accounts.findById(id);
    }

    @Transactional(readOnly = true)
    public Optional<Family> family(Long id) {
        return id == null ? Optional.empty() : families.findById(id);
    }

    public boolean isOwner(ParentAccount a) {
        return a != null && a.getFamilyId() != null && a.getFamilyId().equals(ownerFamilyId());
    }

    /**
     * Ny familj: konto, familj (väntar på godkännande) och första eleven. Mejl med bekräftelselänk skickas;
     * utan SMTP räknas e-posten som bekräftad och ägaren godkänner direkt i admin.
     */
    @Transactional
    public ParentAccount register(String email, String password, String familyName, String studentName, String baseUrl) {
        String e = normalizeEmail(email);
        if (e == null || !EMAIL.matcher(e).matches() || e.length() > 200) {
            throw new IllegalArgumentException("Skriv en riktig e-postadress");
        }
        if (accounts.findByEmailIgnoreCase(e).isPresent()) {
            throw new IllegalArgumentException("Det finns redan ett konto med den e-postadressen");
        }
        // Skydd mot att någon fyller databasen med påhittade familjer
        long pending = families.findAllByOrderByCreatedAtDesc().stream().filter(f -> f.getStatus() == Family.Status.PENDING).count();
        if (pending >= MAX_PENDING) {
            log.warn("Registrering nekad: redan {} familjer väntar på godkännande", pending);
            throw new IllegalArgumentException("Det går inte att skapa nya konton just nu – försök igen senare");
        }
        String hash = Passwords.hash(password);
        String fam = clean(familyName, 80);
        String kid = clean(studentName, 40);
        if (fam.isBlank() || kid.isBlank()) {
            throw new IllegalArgumentException("Skriv familjens namn och elevens förnamn");
        }
        Family f = families.save(new Family(fam, false));
        ParentAccount a = new ParentAccount(f.getId(), e, hash);
        students.create(kid, null, f.getId());
        if (mail.configured()) {
            String token = Passwords.token();
            a.setToken(Passwords.sha256(token), "verify", Instant.now().plus(VERIFY_TTL));
            accounts.save(a);
            mail.send(e, "Bekräfta ditt konto i Pluggis",
                    "Hej!\n\nKlicka på länken för att bekräfta din e-post:\n" + link(baseUrl, "verify", token)
                            + "\n\nSedan väntar ni på att den som kör servern godkänner er familj. Du får ett mejl när det är klart,"
                            + " och då kan du logga in."
                            + "\n\nHar du inte skapat ett konto kan du strunta i det här mejlet.");
        } else {
            a.setVerified(true);
            accounts.save(a);
            notifyOwner(f, e, baseUrl);
        }
        log.info("Ny familj registrerad: {} ({}) – väntar på godkännande", fam, e);
        return a;
    }

    @Transactional
    public boolean verify(String token, String baseUrl) {
        Optional<ParentAccount> a = byToken(token, "verify");
        if (a.isEmpty()) {
            return false;
        }
        ParentAccount acc = a.get();
        acc.setVerified(true);
        acc.setToken(null, null, null);
        families.findById(acc.getFamilyId()).ifPresent(f -> {
            if (f.getStatus() == Family.Status.PENDING) {
                notifyOwner(f, acc.getEmail(), baseUrl);
                // Till familjen: bekräftat, nu väntar ni på godkännande
                try {
                    mail.send(acc.getEmail(), "Ni väntar på godkännande i Pluggis",
                            "Hej!\n\nTack – din e-post är bekräftad och er familj (" + f.getName() + ") är registrerad i Pluggis.\n\n"
                                    + "Nu väntar ni på att den som kör servern godkänner er. Du får ett nytt mejl när det är klart, "
                                    + "och då kan du logga in här: " + base(baseUrl) + "/admin\n\n"
                                    + "Medan ni väntar: skaffa gärna en API-nyckel till Claude på console.anthropic.com "
                                    + "(Billing → köp krediter, t.ex. 10 dollar; sedan API Keys → Create Key). Den lägger ni in i "
                                    + "Pluggis efter godkännandet. Ett Claude Pro- eller Max-abonnemang räcker inte – det behövs en API-nyckel.\n\n"
                                    + "Vad det kostar: ni betalar Anthropic per användning, ungefär 60 kr i månaden per elev vid vanligt "
                                    + "plugg (25–150 kr beroende på hur mycket). Sätt gärna en månadsgräns under Limits i Console.");
                } catch (IllegalStateException e) {
                    log.warn("Kunde inte mejla {}: {}", acc.getEmail(), e.getMessage());
                }
            }
        });
        log.info("E-post bekräftad: {}", acc.getEmail());
        return true;
    }

    /** Skickar länk för nytt lösenord. Säger aldrig om adressen finns (så ingen kan leta konton). */
    @Transactional
    public void forgot(String email, String baseUrl) {
        accounts.findByEmailIgnoreCase(normalizeEmail(email)).ifPresent(a -> {
            if (!mail.configured()) {
                log.warn("Nytt lösenord begärt för {} men ingen SMTP-server är inställd", a.getEmail());
                return;
            }
            String token = Passwords.token();
            a.setToken(Passwords.sha256(token), "reset", Instant.now().plus(RESET_TTL));
            mail.send(a.getEmail(), "Nytt lösenord till Pluggis",
                    "Hej!\n\nKlicka på länken för att välja ett nytt lösenord (gäller en timme):\n" + link(baseUrl, "reset", token)
                            + "\n\nHar du inte bett om det kan du strunta i det här mejlet.");
        });
    }

    @Transactional
    public boolean reset(String token, String password) {
        Optional<ParentAccount> a = byToken(token, "reset");
        if (a.isEmpty()) {
            return false;
        }
        a.get().setPasswordHash(Passwords.hash(password));   // loggar även ut alla andra inloggningar
        a.get().setToken(null, null, null);
        a.get().setVerified(true);   // länken kom till e-posten
        log.info("Nytt lösenord valt för {}", a.get().getEmail());
        return true;
    }

    @Transactional
    public void changePassword(long accountId, String current, String password) {
        ParentAccount a = accounts.findById(accountId).orElseThrow();
        if (a.getPasswordHash() != null && !Passwords.check(current, a.getPasswordHash())) {
            throw new IllegalArgumentException("Nuvarande lösenord stämmer inte");
        }
        a.setPasswordHash(Passwords.hash(password));
    }

    @Transactional
    public void changeEmail(long accountId, String email) {
        String e = normalizeEmail(email);
        if (e == null || !(EMAIL.matcher(e).matches() || "admin".equals(e))) {
            throw new IllegalArgumentException("Skriv en riktig e-postadress");
        }
        ParentAccount a = accounts.findById(accountId).orElseThrow();
        accounts.findByEmailIgnoreCase(e).filter(o -> !o.getId().equals(accountId)).ifPresent(o -> {
            throw new IllegalArgumentException("Det finns redan ett konto med den e-postadressen");
        });
        a.setEmail(e);
    }

    @Transactional
    public void logoutEverywhere(long accountId) {
        accounts.findById(accountId).ifPresent(ParentAccount::bumpSessionVersion);
    }

    /** Lägg till en förälder till i familjen (t.ex. den andra föräldern). Får mejl för att välja lösenord. */
    @Transactional
    public void addParent(Long familyId, String email, String baseUrl) {
        String e = normalizeEmail(email);
        if (e == null || !EMAIL.matcher(e).matches()) {
            throw new IllegalArgumentException("Skriv en riktig e-postadress");
        }
        if (accounts.findByEmailIgnoreCase(e).isPresent()) {
            throw new IllegalArgumentException("Det finns redan ett konto med den e-postadressen");
        }
        if (!mail.configured()) {
            throw new IllegalArgumentException("Servern kan inte skicka mejl än – be den som kör Pluggis ställa in e-post");
        }
        ParentAccount a = new ParentAccount(familyId, e, null);
        String token = Passwords.token();
        a.setToken(Passwords.sha256(token), "reset", Instant.now().plus(VERIFY_TTL));
        accounts.save(a);
        String fam = families.findById(familyId).map(Family::getName).orElse("");
        mail.send(e, "Du har fått ett konto i Pluggis",
                "Hej!\n\nDu har lagts till i familjen " + fam + " i Pluggis. Välj ditt lösenord här (gäller tre dagar):\n"
                        + link(baseUrl, "reset", token));
    }

    @Transactional
    public void removeParent(Long familyId, long accountId, long self) {
        if (accountId == self) {
            throw new IllegalArgumentException("Du kan inte ta bort dig själv");
        }
        accounts.findById(accountId).filter(a -> familyId.equals(a.getFamilyId())).ifPresent(accounts::delete);
    }

    @Transactional(readOnly = true)
    public List<ParentAccount> parents(Long familyId) {
        return accounts.findByFamilyId(familyId);
    }

    // ---- Ägaren: godkänna familjer ----

    @Transactional(readOnly = true)
    public List<Map<String, Object>> list() {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Family f : families.findAllByOrderByCreatedAtDesc()) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", f.getId());
            m.put("name", f.getName());
            m.put("status", f.getStatus().name());
            m.put("owner", f.isOwner());
            m.put("createdAt", f.getCreatedAt());
            m.put("approvedAt", f.getApprovedAt());
            m.put("parents", accounts.findByFamilyId(f.getId()).stream().map(a -> Map.of(
                    "email", a.getEmail(), "verified", a.isVerified(),
                    "lastLoginAt", a.getLastLoginAt() == null ? "" : a.getLastLoginAt().toString())).toList());
            m.put("students", students.inFamily(f.getId()).stream().map(Student::getName).toList());
            m.put("claudeKey", f.getClaudeKey() != null);
            m.put("azureKey", f.getAzureKey() != null);
            m.put("googleKey", f.getGoogleKey() != null);
            out.add(m);
        }
        return out;
    }

    /** Godkänner (eller slår på igen) och mejlar föräldrarna. Svaret säger vad som hände med mejlen. */
    @Transactional
    public String approve(long familyId, String baseUrl) {
        Family f = families.findById(familyId).orElseThrow(() -> new IllegalArgumentException("Hittade ingen familj"));
        boolean wasActive = f.isActive();
        f.approve();
        log.info("Familj godkänd: {} (id {})", f.getName(), f.getId());
        if (wasActive) {
            return "Familjen var redan godkänd – inget mejl skickat";
        }
        if (!mail.configured()) {
            return "Inget mejl skickat: e-posten är inte inställd (System → Server och e-post)";
        }
        List<String> sent = new ArrayList<>();
        List<String> failed = new ArrayList<>();
        {
            for (ParentAccount a : accounts.findByFamilyId(familyId)) {
                try {
                    mail.send(a.getEmail(), "Ni är godkända i Pluggis",
                            "Hej!\n\nEr familj är godkänd i Pluggis. Logga in här: " + base(baseUrl) + "/admin"
                                    + "\n\nKom igång:\n"
                                    + "1. Lägg in er Claude-nyckel under System → Familj och nycklar (krävs – utan den kan Pluggis "
                                    + "inte svara eller göra planer). Nyckeln behöver krediter: köp under Billing i console.anthropic.com, "
                                    + "ungefär 60 kr i månaden per elev. Azure-nyckel för naturligare röster är valfri och gratis.\n"
                                    + "2. Elevens kod finns under System → Elever och koder. Eleven öppnar " + base(baseUrl)
                                    + " och skriver koden.\n"
                                    + "3. Koppla gärna skolans kalender (t.ex. InfoMentor) under Eleven → Kalender.\n\n"
                                    + "Guiden (frågetecknet uppe till höger i Pluggis) visar steg för steg hur ni skaffar nycklarna.");
                    sent.add(a.getEmail());
                } catch (IllegalStateException e) {
                    log.warn("Kunde inte mejla {}: {}", a.getEmail(), e.getMessage());
                    failed.add(a.getEmail() + " (" + e.getMessage() + ")");
                }
            }
        }
        if (!failed.isEmpty()) {
            return "Mejlet gick inte fram till " + String.join(", ", failed);
        }
        return sent.isEmpty() ? "Familjen har ingen förälder att mejla" : "Mejl skickat till " + String.join(", ", sent);
    }

    @Transactional
    public void disable(long familyId) {
        families.findById(familyId).ifPresent(f -> {
            f.disable();
            accounts.findByFamilyId(familyId).forEach(ParentAccount::bumpSessionVersion);
            log.info("Familj avstängd: {} (id {})", f.getName(), f.getId());
        });
    }

    /** Tar bort familjen helt: konton, elever och allt elevernas (läxor, plan, material, poäng …). */
    @Transactional
    public void delete(long familyId) {
        Family f = families.findById(familyId).orElseThrow(() -> new IllegalArgumentException("Hittade ingen familj"));
        if (f.isOwner()) {
            throw new IllegalArgumentException("Ägarens familj kan inte tas bort");
        }
        for (Student s : students.inFamily(familyId)) {
            students.deleteData(s.getId());
        }
        accounts.deleteAll(accounts.findByFamilyId(familyId));
        families.delete(f);
        log.info("Familj borttagen: {} (id {})", f.getName(), familyId);
    }

    // ---- Familjens nycklar ----

    /** Nycklarna i klartext per familj (tomma strängar = saknas), så att varje Claude-anrop slipper databasen. */
    private final java.util.concurrent.ConcurrentHashMap<Long, String[]> keyCache = new java.util.concurrent.ConcurrentHashMap<>();

    private String[] keys(Long familyId) {
        if (familyId == null || familyId < 0) {
            return new String[]{"", "", "", ""};
        }
        return keyCache.computeIfAbsent(familyId, id -> family(id).map(f -> new String[]{
                nz(box.open(f.getClaudeKey())), nz(box.open(f.getAzureKey())), nz(f.getAzureRegion()),
                nz(box.open(f.getGoogleKey()))})
                .orElse(new String[]{"", "", "", ""}));
    }

    private static String nz(String s) {
        return s == null ? "" : s;
    }

    private static String orNull(String s) {
        return s == null || s.isBlank() ? null : s;
    }

    /** Familjens Claude-nyckel i klartext, eller null. */
    public String claudeKey(Long familyId) {
        return orNull(keys(familyId)[0]);
    }

    public String azureKey(Long familyId) {
        return orNull(keys(familyId)[1]);
    }

    public String azureRegion(Long familyId) {
        return orNull(keys(familyId)[2]);
    }

    /** Familjens Google-tjänstekonto (JSON), eller null. */
    public String googleKey(Long familyId) {
        return orNull(keys(familyId)[3]);
    }

    /** Sparar (eller tar bort med tom sträng) familjens Google-nyckel. Kontrolleras av GoogleCalendarClient först. */
    @Transactional
    public void saveGoogleKey(Long familyId, String json) {
        Family f = families.findById(familyId).orElseThrow();
        f.setGoogleKey(json == null || json.isBlank() ? null : box.seal(json.trim()));
        keyCache.remove(familyId);
    }

    /** null lämnar orört, tom sträng tar bort. */
    @Transactional
    public void saveKeys(Long familyId, String claude, String azure, String region) {
        Family f = families.findById(familyId).orElseThrow();
        if (claude != null) {
            String k = claude.trim();
            if (!k.isEmpty() && !k.startsWith("sk-ant-")) {
                throw new IllegalArgumentException("Claude-nyckeln ska börja med sk-ant-");
            }
            f.setClaudeKey(k.isEmpty() ? null : box.seal(k));
        }
        if (azure != null) {
            f.setAzureKey(azure.isBlank() ? null : box.seal(azure.trim()));
        }
        if (region != null) {
            String r = region.trim().toLowerCase(Locale.ROOT);
            if (!r.isEmpty() && !r.matches("[a-z0-9]{3,30}")) {
                throw new IllegalArgumentException("Regionen ska se ut som swedencentral");
            }
            f.setAzureRegion(r.isEmpty() ? null : r);
        }
        keyCache.remove(familyId);
    }

    @Transactional
    public void rename(Long familyId, String name) {
        String n = clean(name, 80);
        if (n.isBlank()) {
            throw new IllegalArgumentException("Skriv familjens namn");
        }
        families.findById(familyId).ifPresent(f -> f.setName(n));
    }

    // ---- Hjälp ----

    private Optional<ParentAccount> byToken(String token, String purpose) {
        if (token == null || token.isBlank()) {
            return Optional.empty();
        }
        return accounts.findByTokenHash(Passwords.sha256(token))
                .filter(a -> purpose.equals(a.getTokenPurpose()))
                .filter(a -> a.getTokenExpires() != null && a.getTokenExpires().isAfter(Instant.now()));
    }

    private void notifyOwner(Family f, String email, String baseUrl) {
        if (!mail.configured()) {
            return;
        }
        // Ägarens e-post; står kontot fortfarande som "admin" går mejlet till adressen servern skickar från
        accounts.findByFamilyId(ownerFamilyId()).stream().map(ParentAccount::getEmail)
                .filter(e -> EMAIL.matcher(e).matches()).findFirst()
                .or(() -> Optional.ofNullable(mail.senderAddress()))
                .ifPresentOrElse(owner -> {
                    try {
                        mail.send(owner, "Ny familj väntar på godkännande: " + f.getName(),
                                "Familjen " + f.getName() + " (" + email + ") har skapat ett konto i Pluggis.\n\n"
                                        + "Godkänn eller ta bort den här: " + base(baseUrl) + "/admin.html#system/familjer");
                    } catch (IllegalStateException e) {
                        log.warn("Kunde inte mejla ägaren: {}", e.getMessage());
                    }
                }, () -> log.warn("Ny familj {} väntar, men ägaren har ingen e-postadress att mejla", f.getName()));
    }

    private String link(String baseUrl, String action, String token) {
        return base(baseUrl) + "/admin.html#" + action + "=" + token;
    }

    /** Bara den inställda serveradressen (se AdminAuthController.baseUrl). */
    private String base(String baseUrl) {
        return mail.publicUrl();
    }

    static String normalizeEmail(String email) {
        return email == null ? null : email.trim().toLowerCase(Locale.ROOT);
    }

    private static String clean(String s, int max) {
        String t = s == null ? "" : s.replaceAll("\\s+", " ").trim();
        return t.length() > max ? t.substring(0, max) : t;
    }
}
