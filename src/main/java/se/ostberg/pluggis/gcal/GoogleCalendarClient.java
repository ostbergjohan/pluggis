package se.ostberg.pluggis.gcal;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.web.client.RestClient;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyFactory;
import java.security.PrivateKey;
import java.security.Signature;
import java.security.spec.PKCS8EncodedKeySpec;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Map;

/**
 * Minimal klient mot Google Calendar API med ett tjänstekonto (ingen SDK): signerar en JWT med
 * tjänstekontots nyckel, byter den mot en åtkomsttoken och anropar REST-API:et.
 * Kalendern måste vara delad med tjänstekontots e-postadress ("Gör ändringar i händelser").
 */
@Component
public class GoogleCalendarClient {

    private static final Logger log = LoggerFactory.getLogger(GoogleCalendarClient.class);
    static final String SCOPE = "https://www.googleapis.com/auth/calendar.events";

    private final GoogleProperties props;
    private final ObjectMapper mapper;
    private final RestClient rest;
    /** Tjänstekontot i secrets/ – ägarens familj (som före flera familjer). */
    private final ServiceAccount fileAccount;
    /** Varje familjs eget tjänstekonto (inlagt i admin) och dess åtkomsttoken. */
    private final java.util.Map<Long, Session> sessions = new java.util.concurrent.ConcurrentHashMap<>();
    private se.ostberg.pluggis.family.FamilyKeys keys;

    record ServiceAccount(String email, PrivateKey key, String tokenUri) {
    }

    /** Ett tjänstekonto med sin token. json = nyckeln det lästes från (för att märka när den byts). */
    private static final class Session {
        final ServiceAccount account;
        final String json;
        String token;
        Instant expires = Instant.EPOCH;

        Session(ServiceAccount account, String json) {
            this.account = account;
            this.json = json;
        }
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setKeys(se.ostberg.pluggis.family.FamilyKeys keys) {
        this.keys = keys;
    }

    /** Aktuell familjs tjänstekonto: eget från admin, för ägaren annars filen i secrets/. null = inget. */
    private Session session() {
        long fam = se.ostberg.pluggis.family.FamilyKeys.familyKey();
        String json = keys == null ? null : keys.google();
        if (json != null) {
            Session s = sessions.get(fam);
            if (s == null || !json.equals(s.json)) {
                ServiceAccount acc = parse(json, mapper);
                s = new Session(acc, json);
                sessions.put(fam, s);
            }
            return s;
        }
        if (fileAccount != null && (keys == null || keys.owner())) {
            return sessions.computeIfAbsent(-1L, k -> new Session(fileAccount, null));
        }
        return null;
    }

    public GoogleCalendarClient(GoogleProperties props, ObjectMapper mapper, RestClient.Builder builder) {
        this.props = props;
        this.mapper = mapper;
        this.rest = builder.clone().build();
        this.fileAccount = load(props, mapper);
        if (fileAccount != null) {
            log.info("Google Kalender påslagen för ägarens familj (tjänstekonto {})", fileAccount.email());
        }
    }

    /** Har aktuell familj ett Google-tjänstekonto? */
    public boolean enabled() {
        try {
            return session() != null;
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    /** E-postadressen kalendern ska delas med. */
    public String serviceAccountEmail() {
        try {
            Session s = session();
            return s == null ? null : s.account.email();
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    /** Läser en tjänstekontonyckel (JSON från Google Cloud) – fel om den inte är en. */
    public static ServiceAccount parse(String json, ObjectMapper mapper) {
        try {
            JsonNode n = mapper.readTree(json.trim());
            if (!"service_account".equals(n.path("type").asText()) || n.path("client_email").asText("").isBlank()
                    || n.path("private_key").asText("").isBlank()) {
                throw new IllegalArgumentException("Det är inte en nyckel för ett tjänstekonto (JSON från Google Cloud → Service Accounts → Keys)");
            }
            String pem = n.path("private_key").asText("")
                    .replace("-----BEGIN PRIVATE KEY-----", "").replace("-----END PRIVATE KEY-----", "")
                    .replaceAll("\\s", "");
            PrivateKey key = KeyFactory.getInstance("RSA").generatePrivate(new PKCS8EncodedKeySpec(Base64.getDecoder().decode(pem)));
            return new ServiceAccount(n.path("client_email").asText(), key,
                    n.path("token_uri").asText("https://oauth2.googleapis.com/token"));
        } catch (IllegalArgumentException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalArgumentException("Kunde inte läsa nyckeln: " + e.getMessage());
        }
    }

    /** Nyckelns tjänstekontoadress (för att visa vilken adress kalendern ska delas med). */
    public String emailOf(String json) {
        return parse(json, mapper).email();
    }

    /** Pluggis egna händelser i kalendern för en elev, inom tidsintervallet. */
    public List<JsonNode> listOwn(String calendarId, String studentKey, Instant from, Instant to) {
        JsonNode r = rest.get()
                .uri(props.apiBaseOrDefault() + "/calendars/{cal}/events?privateExtendedProperty={p}&timeMin={a}&timeMax={b}"
                                + "&singleEvents=true&maxResults=250",
                        calendarId, "pluggisStudent=" + studentKey, from.toString(), to.toString())
                .header("Authorization", "Bearer " + token())
                .retrieve().body(JsonNode.class);
        List<JsonNode> out = new java.util.ArrayList<>();
        if (r != null) {
            r.path("items").forEach(out::add);
        }
        return out;
    }

    public String insert(String calendarId, ObjectNode event) {
        JsonNode r = rest.post().uri(props.apiBaseOrDefault() + "/calendars/{cal}/events", calendarId)
                .header("Authorization", "Bearer " + token())
                .contentType(MediaType.APPLICATION_JSON).body(event)
                .retrieve().body(JsonNode.class);
        return r == null ? null : r.path("id").asText(null);
    }

    public void update(String calendarId, String eventId, ObjectNode event) {
        rest.put().uri(props.apiBaseOrDefault() + "/calendars/{cal}/events/{id}", calendarId, eventId)
                .header("Authorization", "Bearer " + token())
                .contentType(MediaType.APPLICATION_JSON).body(event)
                .retrieve().toBodilessEntity();
    }

    public void delete(String calendarId, String eventId) {
        rest.delete().uri(props.apiBaseOrDefault() + "/calendars/{cal}/events/{id}", calendarId, eventId)
                .header("Authorization", "Bearer " + token())
                .retrieve().toBodilessEntity();
    }

    /** Åtkomsttoken för aktuell familjs tjänstekonto (cachad tills strax före den går ut). */
    synchronized String token() {
        Session s = session();
        if (s == null) {
            throw new IllegalStateException("Google Kalender är inte konfigurerat");
        }
        if (s.token != null && Instant.now().isBefore(s.expires.minusSeconds(60))) {
            return s.token;
        }
        ServiceAccount account = s.account;
        long now = Instant.now().getEpochSecond();
        String header = b64("{\"alg\":\"RS256\",\"typ\":\"JWT\"}");
        String claims;
        try {
            claims = b64(mapper.writeValueAsString(Map.of("iss", account.email(), "scope", SCOPE,
                    "aud", account.tokenUri(), "iat", now, "exp", now + 3600)));
            Signature sig = Signature.getInstance("SHA256withRSA");
            sig.initSign(account.key());
            sig.update((header + "." + claims).getBytes(StandardCharsets.UTF_8));
            String jwt = header + "." + claims + "." + Base64.getUrlEncoder().withoutPadding().encodeToString(sig.sign());
            var form = new LinkedMultiValueMap<String, String>();
            form.add("grant_type", "urn:ietf:params:oauth:grant-type:jwt-bearer");
            form.add("assertion", jwt);
            JsonNode r = rest.post().uri(account.tokenUri()).contentType(MediaType.APPLICATION_FORM_URLENCODED)
                    .body(form).retrieve().body(JsonNode.class);
            if (r == null || !r.hasNonNull("access_token")) {
                throw new IllegalStateException("Google gav ingen åtkomsttoken");
            }
            s.token = r.path("access_token").asText();
            s.expires = Instant.now().plusSeconds(r.path("expires_in").asLong(3600));
            return s.token;
        } catch (java.security.GeneralSecurityException | com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new IllegalStateException("Kunde inte signera inloggningen mot Google: " + e.getMessage(), e);
        }
    }

    private static String b64(String s) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(s.getBytes(StandardCharsets.UTF_8));
    }

    /** Om den angivna filen saknas: ta en JSON-fil i samma mapp som är en tjänstekontonyckel, oavsett namn. */
    static Path findServiceAccountKey(Path dir) {
        if (dir == null || !Files.isDirectory(dir)) {
            return null;
        }
        try (var files = Files.list(dir)) {
            Path found = files.filter(f -> f.toString().endsWith(".json")).filter(f -> {
                try {
                    String s = Files.readString(f);
                    return s.contains("\"service_account\"") && s.contains("private_key");
                } catch (java.io.IOException e) {
                    return false;
                }
            }).sorted().findFirst().orElse(null);
            if (found != null) {
                log.info("Använder Google-nyckeln {}", found.getFileName());
            }
            return found;
        } catch (java.io.IOException e) {
            return null;
        }
    }

    static ServiceAccount load(GoogleProperties props, ObjectMapper mapper) {
        try {
            String json = props.serviceAccountJson();
            if ((json == null || json.isBlank()) && props.serviceAccountFile() != null && !props.serviceAccountFile().isBlank()) {
                Path p = Path.of(props.serviceAccountFile().trim());
                if (!Files.exists(p)) {
                    p = findServiceAccountKey(p.getParent());
                }
                if (p == null || !Files.exists(p)) {
                    log.info("Ingen Google-nyckel ({}) – Google Kalender är avstängt", props.serviceAccountFile());
                    return null;
                }
                json = Files.readString(p);
            }
            if (json == null || json.isBlank()) {
                return null;
            }
            JsonNode n = mapper.readTree(json.trim());
            String pem = n.path("private_key").asText("")
                    .replace("-----BEGIN PRIVATE KEY-----", "").replace("-----END PRIVATE KEY-----", "")
                    .replaceAll("\\s", "");
            PrivateKey key = KeyFactory.getInstance("RSA").generatePrivate(new PKCS8EncodedKeySpec(Base64.getDecoder().decode(pem)));
            String tokenUri = n.path("token_uri").asText("https://oauth2.googleapis.com/token");
            return new ServiceAccount(n.path("client_email").asText(), key, tokenUri);
        } catch (Exception e) {
            log.warn("Kunde inte läsa Google-nyckeln – Google Kalender är avstängt: {}", e.getMessage());
            return null;
        }
    }
}
