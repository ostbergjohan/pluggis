package se.ostberg.pluggis.family;

import com.fasterxml.jackson.databind.node.ObjectNode;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;
import se.ostberg.pluggis.claude.ClaudeClient;
import se.ostberg.pluggis.config.AdminAuth;
import se.ostberg.pluggis.config.AdminAuthController;
import se.ostberg.pluggis.speech.AzureTts;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Familjens egna inställningar (/api/family: namn, föräldrar, nycklar till Claude och Azure) och ägarens sidor
 * (/api/families: godkänna familjer, /api/server: e-post). Ägarsidorna släpps bara fram för ägaren (ApiTokenFilter).
 */
@RestController
public class FamilyController {

    private final FamilyService families;
    private final AdminAuth auth;
    private final MailService mail;
    private final ClaudeClient claude;
    private final AzureTts azure;
    private final se.ostberg.pluggis.gcal.GoogleCalendarClient google;

    public FamilyController(FamilyService families, AdminAuth auth, MailService mail, ClaudeClient claude, AzureTts azure,
                            se.ostberg.pluggis.gcal.GoogleCalendarClient google) {
        this.families = families;
        this.auth = auth;
        this.mail = mail;
        this.claude = claude;
        this.azure = azure;
        this.google = google;
    }

    public record NameRequest(String name) {
    }

    public record KeysRequest(String claude, String azure, String azureRegion) {
    }

    public record EmailRequest(String email) {
    }

    public record GoogleRequest(String json) {
    }

    public record MailRequest(String host, String port, String user, String password, String from, String publicUrl) {
    }

    private ParentAccount me(HttpServletRequest req) {
        return AdminAuthController.account(req, auth).orElseThrow(() -> new IllegalArgumentException("Logga in först"));
    }

    // ---- Den egna familjen ----

    @GetMapping("/api/family")
    public Map<String, Object> family(HttpServletRequest req) {
        ParentAccount me = me(req);
        Long id = me.getFamilyId();
        Family f = families.family(id).orElseThrow();
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("name", f.getName());
        m.put("owner", f.isOwner());
        m.put("email", me.getEmail());
        String ck = families.claudeKey(id);
        String ak = families.azureKey(id);
        m.put("claudeKey", ck != null);
        m.put("claudeHint", hint(ck));
        m.put("azureKey", ak != null);
        m.put("azureHint", hint(ak));
        m.put("azureRegion", families.azureRegion(id) == null ? "" : families.azureRegion(id));
        // Google: tjänstekontots adress (kalendern delas med den); ägaren kan ha nyckeln i secrets/ i stället
        String gk = families.googleKey(id);
        m.put("googleKey", gk != null);
        m.put("googleEmail", google.serviceAccountEmail() == null ? "" : google.serviceAccountEmail());
        m.put("googleFromFile", gk == null && google.enabled());
        // Ägaren: nycklarna i .env gäller när inga är inlagda här
        m.put("envClaude", f.isOwner() && claude.config().apiKey() != null && !claude.config().apiKey().isBlank());
        m.put("envAzure", f.isOwner() && ak == null && azure.enabled());   // AZURE_SPEECH_KEY i .env
        m.put("parents", families.parents(id).stream().map(a -> Map.of("id", a.getId(), "email", a.getEmail(),
                "self", a.getId().equals(me.getId()), "verified", a.isVerified())).toList());
        m.put("mail", mail.configured());
        return m;
    }

    @PutMapping("/api/family")
    public Map<String, Object> rename(@RequestBody NameRequest body, HttpServletRequest req) {
        families.rename(me(req).getFamilyId(), body.name());
        return family(req);
    }

    @PutMapping("/api/family/keys")
    public Map<String, Object> keys(@RequestBody KeysRequest body, HttpServletRequest req) {
        families.saveKeys(me(req).getFamilyId(), body.claude(), body.azure(), body.azureRegion());
        return family(req);
    }

    /** Provar Claude-nyckeln med ett litet anrop (Haiku, några tokens). */
    @PostMapping("/api/family/keys/test-claude")
    public Map<String, Object> testClaude(HttpServletRequest req) {
        me(req);
        try {
            ObjectNode r = claude.newRequest(new se.ostberg.pluggis.config.PluggisProperties.ModelProfile(
                    "claude-haiku-5-5", null, null, 16), "Svara bara: ok");
            r.putArray("messages").addObject().put("role", "user").put("content", "Hej");
            claude.create(r, "key-test");
            return Map.of("ok", true);
        } catch (RuntimeException e) {
            return Map.of("ok", false, "error", short_(e.getMessage()));
        }
    }

    @PostMapping("/api/family/keys/test-azure")
    public Map<String, Object> testAzure(HttpServletRequest req) {
        me(req);
        if (!azure.enabled()) {
            return Map.of("ok", false, "error", "Ingen Azure-nyckel");
        }
        try {
            azure.synthesize("Hej", null, 1.0);
            return Map.of("ok", true);
        } catch (RuntimeException e) {
            return Map.of("ok", false, "error", short_(e.getMessage()));
        }
    }

    /** Familjens Google-tjänstekonto (JSON-filen från Google Cloud). Kontrolleras innan den sparas. */
    @PutMapping("/api/family/google")
    public Map<String, Object> google(@RequestBody GoogleRequest body, HttpServletRequest req) {
        Long id = me(req).getFamilyId();
        String json = body.json() == null ? "" : body.json().trim();
        if (!json.isEmpty()) {
            google.emailOf(json);   // kastar om det inte är en tjänstekontonyckel
        }
        families.saveGoogleKey(id, json);
        return family(req);
    }

    @PutMapping("/api/family/me/email")
    public Map<String, Object> email(@RequestBody EmailRequest body, HttpServletRequest req) {
        families.changeEmail(me(req).getId(), body.email());
        return family(req);
    }

    /** Lägg till den andra föräldern: får ett mejl och väljer sitt lösenord. */
    @PostMapping("/api/family/parents")
    public Map<String, Object> addParent(@RequestBody EmailRequest body, HttpServletRequest req) {
        families.addParent(me(req).getFamilyId(), body.email(), null);
        return family(req);
    }

    @DeleteMapping("/api/family/parents/{id}")
    public Map<String, Object> removeParent(@PathVariable long id, HttpServletRequest req) {
        ParentAccount me = me(req);
        families.removeParent(me.getFamilyId(), id, me.getId());
        return family(req);
    }

    // ---- Ägaren: familjer och server ----

    @GetMapping("/api/families")
    public List<Map<String, Object>> list() {
        return withOwnerEnv(families.list());
    }

    /**
     * Ägarens familj kan ha nycklarna i .env (eller köra på abonnemanget) i stället för inlagda i admin – visa dem
     * också som "ja". Anropet görs av ägaren, så Claude- och Azure-kollarna gäller ägarens familj.
     */
    private List<Map<String, Object>> withOwnerEnv(List<Map<String, Object>> list) {
        for (Map<String, Object> m : list) {
            if (!Boolean.TRUE.equals(m.get("owner"))) {
                continue;
            }
            if (!Boolean.TRUE.equals(m.get("claudeKey"))) {
                if (claude.hasApiKey()) {
                    m.put("claudeKey", true);
                    m.put("claudeVia", ".env");
                } else if (se.ostberg.pluggis.claude.ClaudeCodeRunner.token() != null) {
                    m.put("claudeKey", true);
                    m.put("claudeVia", "abonnemang");
                }
            } else if (se.ostberg.pluggis.claude.ClaudeCodeRunner.token() != null) {
                m.put("claudeVia", "nyckel + abonnemang");
            }
            if (!Boolean.TRUE.equals(m.get("azureKey")) && azure.enabled()) {
                m.put("azureKey", true);
                m.put("azureVia", ".env");
            }
        }
        return list;
    }

    /** Godkänn: svaret har listan och vad som hände med mejlet till familjen. */
    @PostMapping("/api/families/{id}/approve")
    public Map<String, Object> approve(@PathVariable long id) {
        String mailResult = families.approve(id, null);
        return Map.of("families", withOwnerEnv(families.list()), "mail", mailResult);
    }

    @PostMapping("/api/families/{id}/disable")
    public List<Map<String, Object>> disable(@PathVariable long id) {
        families.disable(id);
        return withOwnerEnv(families.list());
    }

    @DeleteMapping("/api/families/{id}")
    public List<Map<String, Object>> delete(@PathVariable long id) {
        families.delete(id);
        return withOwnerEnv(families.list());
    }

    @GetMapping("/api/server/mail")
    public Map<String, Object> mail() {
        return mail.view();
    }

    @PutMapping("/api/server/mail")
    public Map<String, Object> saveMail(@RequestBody MailRequest b) {
        mail.save(b.host(), b.port(), b.user(), b.password(), b.from(), b.publicUrl());
        return mail.view();
    }

    @PostMapping("/api/server/mail/test")
    public Map<String, Object> testMail(HttpServletRequest req) {
        ParentAccount me = me(req);
        if (me.getEmail() == null || !me.getEmail().contains("@")) {
            return Map.of("ok", false, "error", "Ditt konto har e-posten \"" + me.getEmail()
                    + "\" – sätt PLUGGIS_ADMIN_EMAIL i .env och starta om, så skickas testet dit");
        }
        try {
            mail.send(me.getEmail(), "Test från Pluggis", "E-posten fungerar.");
            return Map.of("ok", true, "to", me.getEmail());
        } catch (RuntimeException e) {
            return Map.of("ok", false, "error", short_(e.getMessage()));
        }
    }

    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<Map<String, String>> bad(IllegalArgumentException e) {
        return ResponseEntity.badRequest().body(Map.of("error", e.getMessage()));
    }

    /** "sk-ant-…a1b2": bara slutet visas, aldrig nyckeln. */
    static String hint(String key) {
        return key == null || key.length() < 8 ? "" : key.substring(0, Math.min(7, key.length())) + "…" + key.substring(key.length() - 4);
    }

    private static String short_(String s) {
        String t = String.valueOf(s);
        return t.length() > 200 ? t.substring(0, 200) + "…" : t;
    }
}
