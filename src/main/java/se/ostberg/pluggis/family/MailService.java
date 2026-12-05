package se.ostberg.pluggis.family;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.mail.SimpleMailMessage;
import org.springframework.mail.javamail.JavaMailSenderImpl;
import org.springframework.stereotype.Service;
import se.ostberg.pluggis.settings.SettingsService;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Properties;

/**
 * Skickar mejl (bekräfta konto, nytt lösenord, godkänd familj) via SMTP. Ställs in av ägaren i admin
 * (Inställningar → Server) – t.ex. Gmail med ett applösenord. Utan inställning skickas inga mejl.
 */
@Service
public class MailService {

    private static final Logger log = LoggerFactory.getLogger(MailService.class);

    static final String HOST = "smtp.host";
    static final String PORT = "smtp.port";
    static final String USER = "smtp.user";
    static final String PASSWORD = "smtp.password";
    static final String FROM = "smtp.from";
    static final String PUBLIC_URL = "server.publicUrl";

    private final SettingsService settings;
    private final SecretBox box;

    public MailService(SettingsService settings, SecretBox box) {
        this.settings = settings;
        this.box = box;
    }

    /** SMTP och serverns adress (länkarna i mejlen) är inställda. */
    public boolean configured() {
        return settings.get(HOST).isPresent() && settings.get(FROM).isPresent() && !publicUrl().isBlank();
    }

    /** E-postadressen som skickar (SMTP-användaren, annars avsändarens adress) – reserv för mejl till ägaren. */
    public String senderAddress() {
        String user = settings.get(USER).orElse("");
        if (user.contains("@")) {
            return user.trim();
        }
        String from = settings.get(FROM).orElse("");
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("[^<\\s]+@[^>\\s]+").matcher(from);
        return m.find() ? m.group() : null;
    }

    /** Serverns adress utåt (för länkar i mejlen), t.ex. https://datorn.tailnet.ts.net. */
    public String publicUrl() {
        return settings.get(PUBLIC_URL).map(u -> u.replaceAll("/+$", "")).orElse("");
    }

    public void send(String to, String subject, String text) {
        if (!configured()) {
            String missing = settings.get(HOST).isEmpty() ? "SMTP-server" : settings.get(FROM).isEmpty() ? "avsändare"
                    : "serverns adress utåt";
            log.warn("Mejl till {} skickades inte ({}): {} saknas", to, subject, missing);
            throw new IllegalStateException("E-posten är inte färdig inställd: " + missing + " saknas");
        }
        if (to == null || !to.contains("@")) {
            throw new IllegalStateException("Ingen riktig e-postadress att skicka till (" + to + ")");
        }
        try {
            JavaMailSenderImpl sender = sender();
            SimpleMailMessage m = new SimpleMailMessage();
            m.setFrom(settings.get(FROM).orElseThrow());
            m.setTo(to);
            m.setSubject(subject);
            m.setText(text);
            sender.send(m);
            log.info("Mejl skickat till {}: {}", to, subject);
        } catch (RuntimeException e) {
            log.warn("Mejl till {} misslyckades ({}): {}", to, subject, e.getMessage());
            throw new IllegalStateException("Kunde inte skicka mejl: " + e.getMessage(), e);
        }
    }

    private JavaMailSenderImpl sender() {
        JavaMailSenderImpl s = new JavaMailSenderImpl();
        s.setHost(settings.get(HOST).orElseThrow());
        int port = settings.get(PORT).map(Integer::parseInt).orElse(587);
        s.setPort(port);
        settings.get(USER).ifPresent(s::setUsername);
        String pw = box.open(settings.get(PASSWORD).orElse(null));
        if (pw != null) {
            s.setPassword(pw);
        }
        Properties p = s.getJavaMailProperties();
        p.put("mail.smtp.auth", String.valueOf(settings.get(USER).isPresent()));
        if (port == 465) {
            p.put("mail.smtp.ssl.enable", "true");
        } else {
            p.put("mail.smtp.starttls.enable", "true");
        }
        p.put("mail.smtp.connectiontimeout", "10000");
        p.put("mail.smtp.timeout", "15000");
        p.put("mail.smtp.writetimeout", "15000");
        return s;
    }

    /** Inställningarna utan lösenordet (för admin). */
    public Map<String, Object> view() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("host", settings.get(HOST).orElse(""));
        m.put("port", settings.get(PORT).orElse("587"));
        m.put("user", settings.get(USER).orElse(""));
        m.put("passwordSet", settings.get(PASSWORD).isPresent());
        m.put("from", settings.get(FROM).orElse(""));
        m.put("publicUrl", publicUrl());
        m.put("configured", configured());
        return m;
    }

    /** Sparar; null lämnar ett värde orört, tom sträng tar bort det. */
    public void save(String host, String port, String user, String password, String from, String publicUrl) {
        put(HOST, host);
        if (port != null && !port.isBlank()) {
            int p = Integer.parseInt(port.trim());
            if (p < 1 || p > 65535) {
                throw new IllegalArgumentException("Fel port");
            }
        }
        put(PORT, port);
        put(USER, user);
        if (password != null) {
            settings.put(PASSWORD, password.isBlank() ? "" : box.seal(password));
        }
        put(FROM, from);
        if (publicUrl != null && !publicUrl.isBlank() && !publicUrl.trim().matches("https?://[^\\s]+")) {
            throw new IllegalArgumentException("Adressen ska börja med https:// (eller http://)");
        }
        put(PUBLIC_URL, publicUrl);
    }

    private void put(String key, String value) {
        if (value != null) {
            settings.put(key, value.trim());
        }
    }
}
