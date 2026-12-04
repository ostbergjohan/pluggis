package se.ostberg.pluggis.family;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import se.ostberg.pluggis.settings.SettingsService;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;

/**
 * Krypterar familjernas nycklar (Claude, Azure) i databasen med AES-GCM, så att de inte ligger i klartext i en
 * backup. Huvudnyckeln: PLUGGIS_SECRET_KEY om den är satt (bäst – den ligger då utanför databasen), annars en
 * slumpad som sparas i databasen första gången.
 */
@Component
public class SecretBox {

    private static final String SETTING = "keys.secret";
    private static final SecureRandom RANDOM = new SecureRandom();

    private final SettingsService settings;
    private final String fromEnv;
    private volatile byte[] key;

    public SecretBox(SettingsService settings, @Value("${pluggis.secret-key:}") String fromEnv) {
        this.settings = settings;
        this.fromEnv = fromEnv;
    }

    public String seal(String plain) {
        if (plain == null || plain.isBlank()) {
            return null;
        }
        try {
            byte[] iv = new byte[12];
            RANDOM.nextBytes(iv);
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            c.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key(), "AES"), new GCMParameterSpec(128, iv));
            byte[] enc = c.doFinal(plain.trim().getBytes(StandardCharsets.UTF_8));
            return "v1:" + Base64.getEncoder().encodeToString(iv) + ":" + Base64.getEncoder().encodeToString(enc);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    /** null om det saknas eller inte går att läsa (t.ex. om PLUGGIS_SECRET_KEY bytts). */
    public String open(String sealed) {
        if (sealed == null || !sealed.startsWith("v1:")) {
            return null;
        }
        try {
            String[] p = sealed.split(":");
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            c.init(Cipher.DECRYPT_MODE, new SecretKeySpec(key(), "AES"),
                    new GCMParameterSpec(128, Base64.getDecoder().decode(p[1])));
            return new String(c.doFinal(Base64.getDecoder().decode(p[2])), StandardCharsets.UTF_8);
        } catch (GeneralSecurityException | RuntimeException e) {
            return null;
        }
    }

    private byte[] key() {
        if (key == null) {
            synchronized (this) {
                if (key == null) {
                    String base = fromEnv != null && !fromEnv.isBlank() ? fromEnv : settings.get(SETTING).orElseGet(() -> {
                        byte[] b = new byte[32];
                        RANDOM.nextBytes(b);
                        String s = Base64.getEncoder().encodeToString(b);
                        settings.put(SETTING, s);
                        return s;
                    });
                    try {
                        key = MessageDigest.getInstance("SHA-256").digest(base.getBytes(StandardCharsets.UTF_8));
                    } catch (GeneralSecurityException e) {
                        throw new IllegalStateException(e);
                    }
                }
            }
        }
        return key;
    }
}
