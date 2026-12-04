package se.ostberg.pluggis.config;

import org.springframework.stereotype.Component;
import se.ostberg.pluggis.family.FamilyService;
import se.ostberg.pluggis.family.ParentAccount;
import se.ostberg.pluggis.settings.SettingsService;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.Optional;

/**
 * Inloggning till föräldravyn: e-post och lösenord per förälder (se {@link FamilyService}).
 *
 * <ul>
 *   <li>Lösenorden sparas som PBKDF2-hash (salt, 210 000 varv) – aldrig i klartext.</li>
 *   <li>Inloggad = en signerad cookie "konto.version.giltig-till.HMAC" i 30 dagar. Nytt lösenord eller
 *       "Logga ut på alla enheter" ökar kontots version, så att gamla cookies slutar gälla. En avstängd familj
 *       loggas ut direkt.</li>
 * </ul>
 */
@Component
public class AdminAuth {

    public static final String COOKIE = "pluggis_admin";
    public static final Duration TTL = Duration.ofDays(30);
    public static final int MIN_LENGTH = se.ostberg.pluggis.family.Passwords.MIN_LENGTH;

    static final String SECRET_KEY = "admin.secret";

    private final SettingsService settings;
    private final FamilyService families;
    private final SecureRandom random = new SecureRandom();

    public AdminAuth(SettingsService settings, FamilyService families) {
        this.settings = settings;
        this.families = families;
    }

    /** Ny inloggning för kontot. */
    public String newSession(ParentAccount a) {
        long until = Instant.now().plus(TTL).getEpochSecond();
        String body = a.getId() + "." + a.getSessionVersion() + "." + until;
        return body + "." + sign(body);
    }

    /** Kontot bakom cookien (rätt signatur, inte för gammal, kontot och familjen får logga in). */
    public Optional<ParentAccount> account(String session) {
        if (session == null) {
            return Optional.empty();
        }
        String[] p = session.split("\\.");
        if (p.length != 4) {
            return Optional.empty();
        }
        try {
            String body = p[0] + "." + p[1] + "." + p[2];
            byte[] expected = sign(body).getBytes(StandardCharsets.US_ASCII);
            if (!MessageDigest.isEqual(expected, p[3].getBytes(StandardCharsets.US_ASCII))) {
                return Optional.empty();
            }
            if (Long.parseLong(p[2]) < Instant.now().getEpochSecond()) {
                return Optional.empty();
            }
            return families.activeAccount(Long.parseLong(p[0]), Integer.parseInt(p[1]));
        } catch (NumberFormatException e) {
            return Optional.empty();
        }
    }

    public boolean valid(String session) {
        return account(session).isPresent();
    }

    /** Ur en Cookie-header (WebSocket har ingen servlet-request med färdiga cookies). */
    public Optional<ParentAccount> accountFromCookieHeader(String header) {
        if (header == null) {
            return Optional.empty();
        }
        for (String part : header.split(";")) {
            String c = part.trim();
            if (c.startsWith(COOKIE + "=")) {
                Optional<ParentAccount> a = account(c.substring(COOKIE.length() + 1));
                if (a.isPresent()) {
                    return a;
                }
            }
        }
        return Optional.empty();
    }

    public boolean validCookieHeader(String header) {
        return accountFromCookieHeader(header).isPresent();
    }

    public boolean isOwner(ParentAccount a) {
        return families.isOwner(a);
    }

    private String sign(String value) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret(), "HmacSHA256"));
            return Base64.getUrlEncoder().withoutPadding().encodeToString(mac.doFinal(value.getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    private byte[] secret() {
        return Base64.getDecoder().decode(settings.get(SECRET_KEY).orElseGet(() -> {
            byte[] s = new byte[32];
            random.nextBytes(s);
            String v = Base64.getEncoder().encodeToString(s);
            settings.put(SECRET_KEY, v);
            return v;
        }));
    }
}
