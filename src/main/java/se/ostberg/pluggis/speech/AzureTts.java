package se.ostberg.pluggis.speech;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;

/**
 * Text till tal med Azures neurala svenska röster via REST (ingen SDK behövs).
 * Vid fel, t.ex. 429 när gratisnivåns gräns är nådd, pausas Azure en stund och Piper tar över.
 */
@Component
public class AzureTts {

    private static final Logger log = LoggerFactory.getLogger(AzureTts.class);
    public static final String PREFIX = "azure:";

    public record Voice(String id, String name, String gender) {
    }

    /** Svenska neurala röster. */
    /** Röster för språkämnen (glosor, fraser): språkkod → Azure-röst. */
    public static final java.util.Map<String, String> LANGUAGE_VOICES = java.util.Map.of(
            "es", "es-ES-ElviraNeural",
            "de", "de-DE-KatjaNeural",
            "fr", "fr-FR-DeniseNeural",
            "en", "en-GB-SoniaNeural");

    /** Röst för ett språk ("es", "spanska", "es-ES" …), eller null om det inte finns. */
    public static String voiceFor(String lang) {
        if (lang == null) {
            return null;
        }
        String l = lang.trim().toLowerCase(java.util.Locale.ROOT);
        if (l.startsWith("span") || l.startsWith("es")) return LANGUAGE_VOICES.get("es");
        if (l.startsWith("tys") || l.startsWith("de") || l.startsWith("ger")) return LANGUAGE_VOICES.get("de");
        if (l.startsWith("fra") || l.startsWith("fr")) return LANGUAGE_VOICES.get("fr");
        if (l.startsWith("eng") || l.startsWith("en")) return LANGUAGE_VOICES.get("en");
        return null;
    }

    public static final List<Voice> VOICES = List.of(
            new Voice("sv-SE-SofieNeural", "Sofie", "kvinna"),
            new Voice("sv-SE-HilleviNeural", "Hillevi", "kvinna"),
            new Voice("sv-SE-MattiasNeural", "Mattias", "man"));

    private final AzureTtsProperties props;
    private final RestClient rest;
    private final MeterRegistry meters;
    /** Paus efter fel, per familj (varje familj har sin egen nyckel och gräns). */
    private final java.util.Map<Long, Instant> pausedUntil = new java.util.concurrent.ConcurrentHashMap<>();
    private se.ostberg.pluggis.family.FamilyKeys keys;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setKeys(se.ostberg.pluggis.family.FamilyKeys keys) {
        this.keys = keys;
    }

    /** Nyckel och region för anropet: familjens egna (admin), för ägaren annars .env. null = ingen Azure. */
    private String[] credentials() {
        String key = keys == null ? null : keys.azureKey();
        if (key != null) {
            String region = keys.azureRegion();
            return new String[]{key, region != null ? region : props.regionOrDefault()};
        }
        if ((keys == null || keys.owner()) && props.enabled()) {
            return new String[]{props.key(), props.regionOrDefault()};
        }
        return null;
    }

    private static Long familyKey() {
        Long f = se.ostberg.pluggis.student.StudentFamily.current();
        return f == null ? 0L : f;
    }
    private se.ostberg.pluggis.usage.UsageService usage;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setUsage(se.ostberg.pluggis.usage.UsageService usage) {
        this.usage = usage;
    }

    public AzureTts(AzureTtsProperties props, RestClient.Builder builder, MeterRegistry meters) {
        this.props = props;
        this.meters = meters;
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(5_000);
        factory.setReadTimeout(20_000);
        this.rest = builder.clone()
                .requestFactory(factory)
                .build();
        if (props.enabled()) {
            log.info("Azure-röster påslagna (region {})", props.regionOrDefault());
        }
    }

    /** Har aktuell familj Azure (egen nyckel, eller ägarens i .env)? */
    public boolean enabled() {
        return credentials() != null;
    }

    /** Tillgänglig just nu (påslagen och inte pausad efter fel). */
    public boolean available() {
        return enabled() && Instant.now().isAfter(pausedUntil.getOrDefault(familyKey(), Instant.EPOCH));
    }

    public static boolean isAzureVoice(String voice) {
        return voice != null && voice.startsWith(PREFIX);
    }

    /**
     * @param voice  t.ex. "azure:sv-SE-SofieNeural" (eller utan prefix)
     * @param speed  1.0 = normalt, 0.7–1.4
     * @return wav (24 kHz, 16 bit, mono)
     */
    public byte[] synthesize(String text, String voice, double speed) {
        String name = voice == null || voice.isBlank() ? VOICES.get(0).id()
                : voice.startsWith(PREFIX) ? voice.substring(PREFIX.length()) : voice;
        int ratePercent = (int) Math.round((speed - 1.0) * 100);
        // språket står först i röstens namn, t.ex. "es-ES-ElviraNeural"
        String xmlLang = name.matches("^[a-z]{2}-[A-Z]{2}-.*") ? name.substring(0, 5) : "sv-SE";
        String ssml = "<speak version='1.0' xml:lang='" + xmlLang + "'><voice name='" + escape(name) + "'>"
                + "<prosody rate='" + (ratePercent >= 0 ? "+" : "") + ratePercent + "%'>" + escape(text)
                + "</prosody></voice></speak>";
        String[] cred = credentials();
        if (cred == null) {
            throw new IllegalStateException("Ingen Azure-nyckel för familjen");
        }
        Timer.Sample sample = Timer.start(meters);
        String outcome = "error";
        try {
            byte[] wav = rest.post().uri("https://" + cred[1] + ".tts.speech.microsoft.com/cognitiveservices/v1")
                    .header("Ocp-Apim-Subscription-Key", cred[0])
                    .header("Content-Type", "application/ssml+xml")
                    .header("X-Microsoft-OutputFormat", "riff-24khz-16bit-mono-pcm")
                    .header("User-Agent", "pluggis")
                    .body(ssml.getBytes(StandardCharsets.UTF_8))
                    .retrieve()
                    .body(byte[].class);
            outcome = "ok";
            meters.counter("pluggis.speech.azure.characters").increment(text.length());
            if (usage != null) {
                usage.recordTts("azure", text.length());
            }
            return wav;
        } catch (RuntimeException e) {
            // 429 = för många anrop eller månadens gratisgräns nådd. Pausa och låt Piper ta över.
            boolean quota = String.valueOf(e.getMessage()).contains("429");
            Duration pause = quota ? Duration.ofMinutes(10) : Duration.ofSeconds(60);
            pausedUntil.put(familyKey(), Instant.now().plus(pause));
            log.warn("Azure-rösten svarade inte ({}), Piper tar över i {} min", quota ? "gräns nådd" : e.getMessage(),
                    pause.toMinutes() == 0 ? 1 : pause.toMinutes());
            throw e;
        } finally {
            sample.stop(meters.timer("pluggis.speech.azure", "outcome", outcome));
        }
    }

    static String escape(String s) {
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
                .replace("\"", "&quot;").replace("'", "&apos;");
    }
}
