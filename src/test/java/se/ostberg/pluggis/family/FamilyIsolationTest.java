package se.ostberg.pluggis.family;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;

import java.nio.charset.StandardCharsets;
import java.time.LocalDate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Två familjer på samma server: en ny familj väntar på godkännande, och ser sedan bara sina egna elever,
 * läxor och enheter – aldrig ägarens. Ägarsidorna och ägarens nycklar är stängda för den.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureMockMvc
@TestPropertySource(properties = {
        "pluggis.admin-password=test-password",
        "pluggis.anthropic.api-key=test",
        "pluggis.anthropic.base-url=http://127.0.0.1:9",
        "spring.datasource.url=jdbc:h2:mem:families;DB_CLOSE_DELAY=-1",
        "pluggis.speech.base-url=",
        "pluggis.calendar.sync-cron=-",
        "pluggis.reminders.start-cron=-",
        "pluggis.reminders.nudge-cron=-"
})
class FamilyIsolationTest {

    @Autowired
    MockMvc mvc;
    @Autowired
    ObjectMapper mapper;

    private JsonNode json(String s) throws Exception {
        return mapper.readTree(s);
    }

    private Cookie login(String email, String password, int expect) throws Exception {
        var res = mvc.perform(post("/auth/login").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"" + email + "\",\"password\":\"" + password + "\"}"))
                .andExpect(status().is(expect)).andReturn().getResponse();
        return res.getCookie(se.ostberg.pluggis.config.AdminAuth.COOKIE);
    }

    private String body(org.springframework.test.web.servlet.RequestBuilder b) throws Exception {
        return mvc.perform(b).andExpect(status().is2xxSuccessful()).andReturn().getResponse()
                .getContentAsString(StandardCharsets.UTF_8);
    }

    @Test
    void nyFamiljVantarPaGodkannandeOchSerBaraSittEget() throws Exception {
        Cookie owner = login("", "test-password", 200);
        // Ägarens läxa
        String ownerHw = body(post("/api/homework").cookie(owner).contentType(MediaType.APPLICATION_JSON)
                .content("{\"title\":\"Ägarens hemliga läxa\",\"dueDate\":\"" + LocalDate.now().plusDays(3) + "\"}"));
        long ownerHwId = json(ownerHw).path("id").asLong();
        String ownerDevice = json(body(get("/api/students").cookie(owner))).get(0).path("deviceId").asText();

        // Ny familj registrerar sig (utan e-postserver räknas e-posten som bekräftad)
        mvc.perform(post("/auth/register").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"anna@example.com\",\"password\":\"annas-losen\",\"familyName\":\"Familjen Berg\",\"studentName\":\"Olle\"}"))
                .andExpect(status().isOk());
        // Väntar på godkännande: kan inte logga in
        assertThat(login("anna@example.com", "annas-losen", 403)).isNull();
        // Fel lösenord
        login("anna@example.com", "fel-losen", 401);

        // Bara ägaren ser och godkänner familjer
        JsonNode list = json(body(get("/api/families").cookie(owner)));
        long bergId = -1;
        for (JsonNode f : list) {
            if (f.path("name").asText().equals("Familjen Berg")) {
                bergId = f.path("id").asLong();
                assertThat(f.path("status").asText()).isEqualTo("PENDING");
            }
        }
        assertThat(bergId).isPositive();
        body(post("/api/families/" + bergId + "/approve").cookie(owner));

        Cookie anna = login("anna@example.com", "annas-losen", 200);
        JsonNode status = json(body(get("/auth/status").cookie(anna)));
        assertThat(status.path("owner").asBoolean()).isFalse();
        assertThat(status.path("familyName").asText()).isEqualTo("Familjen Berg");

        // Bara sin egen elev
        JsonNode kids = json(body(get("/api/students").cookie(anna)));
        assertThat(kids).hasSize(1);
        assertThat(kids.get(0).path("name").asText()).isEqualTo("Olle");
        long olle = kids.get(0).path("id").asLong();

        // Ägarens läxor syns inte, inte ens med ägarens elev vald
        assertThat(body(get("/api/homework").cookie(anna))).doesNotContain("Ägarens hemliga läxa");
        long ownerKid = json(body(get("/api/students").cookie(owner))).get(0).path("id").asLong();
        assertThat(body(get("/api/homework").cookie(anna).header("X-Pluggis-Student", String.valueOf(ownerKid))))
                .doesNotContain("Ägarens hemliga läxa");
        mvc.perform(put("/api/homework/" + ownerHwId).cookie(anna).contentType(MediaType.APPLICATION_JSON)
                .content("{\"title\":\"kapad\"}")).andExpect(status().is4xxClientError());
        assertThat(body(get("/api/homework").cookie(owner))).contains("Ägarens hemliga läxa");
        // Ägarens enhet: nekad
        mvc.perform(get("/api/devices/" + ownerDevice + "/rewards").cookie(anna)).andExpect(status().isForbidden());
        mvc.perform(get("/api/plan/today").cookie(anna).param("deviceId", ownerDevice)).andExpect(status().isForbidden());
        // Okänt enhets-id: bara ägaren
        mvc.perform(get("/api/devices/nagon-annans/rewards").cookie(anna)).andExpect(status().isForbidden());
        // Ägarens elev går inte att ändra eller ta bort
        mvc.perform(put("/api/students/" + ownerKid).cookie(anna).contentType(MediaType.APPLICATION_JSON)
                .content("{\"name\":\"x\"}")).andExpect(status().isBadRequest());
        mvc.perform(delete("/api/students/" + ownerKid).cookie(anna)).andExpect(status().isBadRequest());
        // Ägarsidorna
        mvc.perform(get("/api/families").cookie(anna)).andExpect(status().isForbidden());
        mvc.perform(get("/api/backups").cookie(anna)).andExpect(status().isForbidden());
        mvc.perform(get("/api/logs").cookie(anna)).andExpect(status().isForbidden());
        mvc.perform(get("/api/server/mail").cookie(anna)).andExpect(status().isForbidden());
        mvc.perform(get("/api/chat/link").cookie(anna)).andExpect(status().isForbidden());
        mvc.perform(post("/api/firmware/check").cookie(anna)).andExpect(status().isForbidden());
        mvc.perform(get("/api/claude").cookie(anna)).andExpect(status().isForbidden());
        // Google Kalender: egen per familj – öppen, men inget tjänstekonto än (ägarens används aldrig)
        assertThat(body(get("/api/google-calendar").cookie(anna))).contains("\"enabled\":false");

        // Egen läxa syns för den egna familjen men inte för ägaren
        body(post("/api/homework").cookie(anna).contentType(MediaType.APPLICATION_JSON)
                .content("{\"title\":\"Olles läxa\",\"dueDate\":\"" + LocalDate.now().plusDays(3) + "\"}"));
        assertThat(body(get("/api/homework").cookie(anna).header("X-Pluggis-Student", String.valueOf(olle)))).contains("Olles läxa");
        assertThat(body(get("/api/homework").cookie(owner))).doesNotContain("Olles läxa");

        // Nycklar: ingen än – ägarens .env-nyckel används aldrig för en annan familj
        JsonNode fam = json(body(get("/api/family").cookie(anna)));
        assertThat(fam.path("claudeKey").asBoolean()).isFalse();
        assertThat(fam.path("envClaude").asBoolean()).isFalse();
        mvc.perform(put("/api/family/keys").cookie(anna).contentType(MediaType.APPLICATION_JSON)
                .content("{\"claude\":\"inte-en-nyckel\"}")).andExpect(status().isBadRequest());
        fam = json(body(put("/api/family/keys").cookie(anna).contentType(MediaType.APPLICATION_JSON)
                .content("{\"claude\":\"sk-ant-api03-abcdefghijklmnop\",\"azureRegion\":\"swedencentral\"}")));
        assertThat(fam.path("claudeKey").asBoolean()).isTrue();
        assertThat(fam.path("claudeHint").asText()).isEqualTo("sk-ant-…mnop");
        assertThat(fam.toString()).doesNotContain("abcdefghijklmnop");

        // Avstängd familj loggas ut direkt
        body(post("/api/families/" + bergId + "/disable").cookie(owner));
        mvc.perform(get("/api/students").cookie(anna)).andExpect(status().isUnauthorized());
        login("anna@example.com", "annas-losen", 403);

        // Borttagen familj: elever och läxor försvinner
        body(delete("/api/families/" + bergId).cookie(owner));
        assertThat(body(get("/api/families").cookie(owner))).doesNotContain("Familjen Berg");
        login("anna@example.com", "annas-losen", 401);
    }

    @Test
    void sakerhetsrubrikerOchAnnanSajtNekas() throws Exception {
        var res = mvc.perform(get("/api/students").cookie(login("", "test-password", 200)))
                .andExpect(status().isOk()).andReturn().getResponse();
        assertThat(res.getHeader("Content-Security-Policy")).contains("frame-ancestors 'none'").contains("object-src 'none'");
        assertThat(res.getHeader("X-Frame-Options")).isEqualTo("DENY");
        assertThat(res.getHeader("X-Content-Type-Options")).isEqualTo("nosniff");
        assertThat(res.getHeader("Cache-Control")).isEqualTo("no-store");
        // Ett formulär på en annan sajt som försöker logga in eller ändra något
        mvc.perform(post("/auth/login").header("Origin", "https://evil.example").contentType(MediaType.APPLICATION_JSON)
                .content("{\"password\":\"test-password\"}")).andExpect(status().isForbidden());
        // Samma sajt går bra
        mvc.perform(post("/auth/login").header("Origin", "http://localhost").header("Host", "localhost")
                .contentType(MediaType.APPLICATION_JSON).content("{\"password\":\"test-password\"}")).andExpect(status().isOk());
    }

    @Test
    void kontotSparrasEfterForMangaFelLosenord() throws Exception {
        mvc.perform(post("/auth/register").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"lisa@example.com\",\"password\":\"lisas-losen\",\"familyName\":\"Familjen Ek\",\"studentName\":\"Ida\"}"))
                .andExpect(status().isOk());
        int last = 0;
        for (int i = 0; i < 12; i++) {
            last = mvc.perform(post("/auth/login").contentType(MediaType.APPLICATION_JSON).with(r -> { r.setRemoteAddr("10.0.0." + (r.hashCode() % 200 + 1)); return r; })
                    .content("{\"email\":\"lisa@example.com\",\"password\":\"fel-" + i + "\"}")).andReturn().getResponse().getStatus();
        }
        assertThat(last).isEqualTo(429);   // spärrat för kontot, oavsett adress
    }
}
