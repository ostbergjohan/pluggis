package se.ostberg.pluggis.config;

import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.ResponseCookie;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import se.ostberg.pluggis.family.Family;
import se.ostberg.pluggis.family.FamilyService;
import se.ostberg.pluggis.family.MailService;
import se.ostberg.pluggis.family.ParentAccount;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

/**
 * Inloggning till föräldravyn (/auth, utanför /api): e-post och lösenord. Nya familjer registrerar sig själva,
 * bekräftar e-posten via mejl och väntar sedan på att ägaren godkänner dem. Glömt lösenord → länk i mejl.
 * Ägaren kan logga in med bara lösenordet (som före flera familjer).
 */
@RestController
@RequestMapping("/auth")
public class AdminAuthController {

    private static final Logger log = LoggerFactory.getLogger(AdminAuthController.class);
    private static final String ACCOUNT_ATTR = "pluggis.parentAccount";

    private final AdminAuth auth;
    private final FamilyService families;
    private final MailService mail;
    private final LoginGuard guard = new LoginGuard(10, Duration.ofMinutes(10));
    /** Per konto (e-post): stoppar gissning av ett lösenord från många adresser. */
    private final LoginGuard accountGuard = new LoginGuard(10, Duration.ofMinutes(15));
    /** Registrering och glömt lösenord: färre försök, så att ingen kan spamma mejl. */
    private final LoginGuard mailGuard = new LoginGuard(5, Duration.ofHours(1));

    public AdminAuthController(AdminAuth auth, FamilyService families, MailService mail) {
        this.auth = auth;
        this.families = families;
        this.mail = mail;
    }

    public record LoginRequest(String email, String password) {
    }

    public record PasswordRequest(String current, String password) {
    }

    public record RegisterRequest(String email, String password, String familyName, String studentName) {
    }

    public record TokenRequest(String token, String password) {
    }

    public record EmailRequest(String email) {
    }

    /** Inloggad? Vem, vilken familj, och är det ägaren? */
    @GetMapping("/status")
    public Map<String, Object> status(HttpServletRequest req) {
        Map<String, Object> m = new LinkedHashMap<>();
        Optional<ParentAccount> a = account(req, auth);
        m.put("loggedIn", a.isPresent());
        m.put("passwordSet", true);
        m.put("mail", mail.configured());
        a.ifPresent(acc -> {
            m.put("email", acc.getEmail());
            m.put("owner", auth.isOwner(acc));
            m.put("familyId", acc.getFamilyId());
            m.put("familyName", families.family(acc.getFamilyId()).map(Family::getName).orElse(""));
        });
        return m;
    }

    @PostMapping("/login")
    public ResponseEntity<?> login(@RequestBody LoginRequest body, HttpServletRequest req, HttpServletResponse res) {
        String ip = req.getRemoteAddr();
        if (!guard.allow(ip)) {
            return ResponseEntity.status(429).body(Map.of("error", "För många försök – vänta en stund"));
        }
        String email = body.email();
        if (email == null || email.isBlank() || "admin".equalsIgnoreCase(email.trim())) {
            // Bara lösenordet: ägarens konto (som innan det fanns flera familjer)
            email = families.parents(families.ownerFamilyId()).stream().findFirst().map(ParentAccount::getEmail).orElse("");
        }
        String key = email == null ? "" : email.trim().toLowerCase(java.util.Locale.ROOT);
        if (!accountGuard.allow(key)) {
            log.warn("Inloggning till {} spärrad en stund: för många fel lösenord (senast från {})", key, ip);
            return ResponseEntity.status(429).body(Map.of("error", "För många försök – vänta en stund"));
        }
        FamilyService.Login r = families.login(email, body.password());
        switch (r.result()) {
            case OK -> {
                guard.success(ip);
                accountGuard.success(key);
                setCookie(req, res, auth.newSession(r.account()), AdminAuth.TTL);
                log.info("Inloggad i föräldravyn: {} från {}", r.account().getEmail(), ip);
                return ResponseEntity.ok(Map.of("ok", true));
            }
            case UNVERIFIED -> {
                return ResponseEntity.status(403).body(Map.of("error",
                        "Bekräfta din e-post först – klicka på länken i mejlet vi skickade", "reason", "unverified"));
            }
            case PENDING -> {
                return ResponseEntity.status(403).body(Map.of("error",
                        "Er familj väntar på att bli godkänd. Du får ett mejl när det är klart.", "reason", "pending"));
            }
            case DISABLED -> {
                return ResponseEntity.status(403).body(Map.of("error", "Kontot är avstängt", "reason", "disabled"));
            }
            default -> {
                guard.failure(ip);
                accountGuard.failure(key);
                log.warn("Fel inloggning till föräldravyn från {}", ip);
                return ResponseEntity.status(401).body(Map.of("error", "Fel e-post eller lösenord"));
            }
        }
    }

    @PostMapping("/register")
    public ResponseEntity<?> register(@RequestBody RegisterRequest body, HttpServletRequest req) {
        if (!mailGuard.allow(req.getRemoteAddr())) {
            return ResponseEntity.status(429).body(Map.of("error", "För många försök – vänta en stund"));
        }
        mailGuard.failure(req.getRemoteAddr());   // räknar alla registreringar från adressen
        try {
            families.register(body.email(), body.password(), body.familyName(), body.studentName(), baseUrl(req));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("error", e.getMessage()));
        } catch (IllegalStateException e) {
            return ResponseEntity.status(502).body(Map.of("error", e.getMessage()));
        }
        return ResponseEntity.ok(Map.of("ok", true, "verify", mail.configured()));
    }

    @PostMapping("/verify")
    public ResponseEntity<?> verify(@RequestBody TokenRequest body, HttpServletRequest req) {
        return families.verify(body.token(), baseUrl(req))
                ? ResponseEntity.ok(Map.of("ok", true))
                : ResponseEntity.badRequest().body(Map.of("error", "Länken gäller inte längre"));
    }

    @PostMapping("/forgot")
    public ResponseEntity<?> forgot(@RequestBody EmailRequest body, HttpServletRequest req) {
        if (!mailGuard.allow(req.getRemoteAddr())) {
            return ResponseEntity.status(429).body(Map.of("error", "För många försök – vänta en stund"));
        }
        mailGuard.failure(req.getRemoteAddr());
        try {
            families.forgot(body.email(), baseUrl(req));
        } catch (IllegalStateException e) {
            log.warn("Glömt lösenord: {}", e.getMessage());
        }
        return ResponseEntity.ok(Map.of("ok", true, "mail", mail.configured()));
    }

    @PostMapping("/reset")
    public ResponseEntity<?> reset(@RequestBody TokenRequest body, HttpServletRequest req, HttpServletResponse res) {
        try {
            if (!families.reset(body.token(), body.password())) {
                return ResponseEntity.badRequest().body(Map.of("error", "Länken gäller inte längre – be om en ny"));
            }
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("error", e.getMessage()));
        }
        return ResponseEntity.ok(Map.of("ok", true));
    }

    /** Byt lösenord (inloggad). */
    @PostMapping("/password")
    public ResponseEntity<?> setPassword(@RequestBody PasswordRequest body, HttpServletRequest req, HttpServletResponse res) {
        Optional<ParentAccount> a = account(req, auth);
        if (a.isEmpty()) {
            return ResponseEntity.status(401).body(Map.of("error", "Logga in först"));
        }
        try {
            families.changePassword(a.get().getId(), body.current(), body.password());
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("error", e.getMessage()));
        }
        log.info("Lösenord bytt för {} från {}", a.get().getEmail(), req.getRemoteAddr());
        families.account(a.get().getId()).ifPresent(acc -> setCookie(req, res, auth.newSession(acc), AdminAuth.TTL));
        return ResponseEntity.ok(Map.of("ok", true));
    }

    @PostMapping("/logout")
    public Map<String, Object> logout(HttpServletRequest req, HttpServletResponse res) {
        setCookie(req, res, "", Duration.ZERO);
        return Map.of("ok", true);
    }

    /** Alla webbläsare och telefoner för det här kontot loggas ut (t.ex. om en telefon kommit bort). */
    @PostMapping("/logout-all")
    public ResponseEntity<?> logoutAll(HttpServletRequest req, HttpServletResponse res) {
        Optional<ParentAccount> a = account(req, auth);
        if (a.isEmpty()) {
            return ResponseEntity.status(401).body(Map.of("error", "Logga in först"));
        }
        families.logoutEverywhere(a.get().getId());
        setCookie(req, res, "", Duration.ZERO);
        log.info("Föräldravyn: {} utloggad på alla enheter (från {})", a.get().getEmail(), req.getRemoteAddr());
        return ResponseEntity.ok(Map.of("ok", true));
    }

    /** Inloggat konto för anropet (läses en gång per anrop). */
    public static Optional<ParentAccount> account(HttpServletRequest req, AdminAuth auth) {
        Object cached = req.getAttribute(ACCOUNT_ATTR);
        if (cached instanceof ParentAccount a) {
            return Optional.of(a);
        }
        if (cached != null) {
            return Optional.empty();
        }
        Optional<ParentAccount> found = Optional.empty();
        Cookie[] cookies = req.getCookies();
        if (cookies != null) {
            for (Cookie c : cookies) {
                if (AdminAuth.COOKIE.equals(c.getName())) {
                    found = auth.account(c.getValue());
                    if (found.isPresent()) {
                        break;
                    }
                }
            }
        }
        req.setAttribute(ACCOUNT_ATTR, found.isPresent() ? found.get() : Boolean.FALSE);
        return found;
    }

    static boolean hasValidCookie(HttpServletRequest req, AdminAuth auth) {
        return account(req, auth).isPresent();
    }

    /**
     * Länkar i mejl byggs bara av serveradressen ägaren ställt in (Inställningar → Server) – aldrig av
     * anropets Host-header, som vem som helst kan sätta (då kunde någon få en återställningslänk till sin egen sida).
     */
    static String baseUrl(HttpServletRequest req) {
        return null;
    }

    private static void setCookie(HttpServletRequest req, HttpServletResponse res, String value, Duration maxAge) {
        res.addHeader("Set-Cookie", ResponseCookie.from(AdminAuth.COOKIE, value)
                .httpOnly(true).secure(req.isSecure()).sameSite("Strict").path("/").maxAge(maxAge).build().toString());
    }
}
