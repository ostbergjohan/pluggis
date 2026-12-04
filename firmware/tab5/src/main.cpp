// Pluggis på M5Stack Tab5 – skrivbordsskärmen.
//
// Pratar med Pluggis-servern över WebSocket enligt docs/protocol.md:
//  - visar coachens svar, "tänker", timern för passet, flashkort och poäng
//  - knappar på pekskärmen: Börja/Hjälp, Avsluta, och håll in "Prata" för att prata
//  - rösten spelas in (16 kHz mono) och skickas som wav; svaret spelas upp mening för mening
//
// Gränssnittet ritas med LVGL 9 i ui.cpp (simulator i sim/). Ingen kamera ännu, ingen Dual Button.

#include <M5Unified.h>
#include <lvgl.h>
#include "ui.h"
#include "brand.h"   // loggan och figuren (PNG)
#include <WiFi.h>
#include <WebSocketsClient.h>
#include <ArduinoJson.h>
#include <HTTPClient.h>
#include <WiFiClientSecure.h>
#include <Update.h>
#include <esp_ota_ops.h>
#include <Preferences.h>
#include <deque>
#include <vector>
#include <map>
#include <algorithm>
#include <time.h>

#if __has_include("config.h")
#include "config.h"
#else
#warning "include/config.h saknas – bygger med config.example.h (kopiera och fyll i innan du flashar)"
#include "config.example.h"
#endif
#ifndef PLUGGIS_TLS
#define PLUGGIS_TLS false   // true: servern nås via https (t.ex. Tailscale Funnel), sätt då PLUGGIS_PORT 443
#endif

// Inloggning: elevens kod (PLUGGIS_CODE) – servern vet vilken elev den hör till. Det finns ingen föräldertoken.
// Allt går också att ändra på skärmen (Inställningar) och sparas då i Tab5 – det går före config.h.

#ifndef PLUGGIS_IDLE_MINUTES
#define PLUGGIS_IDLE_MINUTES 5   // stäng av efter så många minuter utan aktivitet (0 = aldrig)
#endif

/** Inställningarna som gäller: sparade i Tab5 (Preferences) eller standard från config.h. */
struct Cfg {
  String host;
  int port = 8080;
  bool tls = false;   // https (t.ex. Tailscale Funnel: https://datorn.tailnet.ts.net)
  String auth;        // elevkoden (eller förälderns token i en äldre config.h)
  String device;      // enhets-id i anropen; med elevkod byter servern till elevens eget
  bool code = false;  // auth är en elevkod
  int idleMin = 5;    // stäng av efter (0 = aldrig)
  int bright = 200;   // ljusstyrka 30–255
  int clockMode = 1;  // klocka på laddaren när ingen rör den: 0 av, 1 kl 15–21, 2 kl 7–22
};
static Cfg cfg;

#include "root_ca.h"

/** Anslutningen för ett anrop: vanlig http hemma, eller https (kollar certifikatet mot Let's Encrypts rötter). */
struct NetClient {
  WiFiClient plain;
  WiFiClientSecure sec;
  WiFiClient& get(bool tls) {
    if (!tls) return plain;
    sec.setCACert(PLUGGIS_ROOT_CA);
    return sec;
  }
};

/** "http://192.168.1.20:8080" eller "https://datorn.tailnet.ts.net" (standardporten skrivs inte ut). */
static String baseUrl(const String& host, int port, bool tls) {
  bool std = tls ? port == 443 : port == 80;
  return String(tls ? "https://" : "http://") + host + (std ? String() : ":" + String(port));
}
static String baseUrl() { return baseUrl(cfg.host, cfg.port, cfg.tls); }

// ---- Firmware-version: sätts av CI (t.ex. 2026.11.27.1430-ab12cd3); byggt lokalt: "egen" + datum
#ifndef PLUGGIS_FW_VERSION
#define PLUGGIS_FW_VERSION ""
#endif
static String fwVersion() { return strlen(PLUGGIS_FW_VERSION) ? String(PLUGGIS_FW_VERSION) : String("egen ") + __DATE__; }
static String fwNote, fwNew;              // inställningarna: status och ny version som kan installeras
static ui::Tone fwTone = ui::Tone::Muted;
static bool fwBusy = false;

static uint32_t lastActivity = 0;
static bool pendingPractice = false;   // coachen bad om en övning (startas från loop())
static String pendingKind;
static long pendingHw = 0;
static bool asleep = false, idleWarned = false;
static bool booting = true;   // startskärmen visas tills WiFi och läxorna är på plats
static String wsLast = "inte startad";   // senaste som hänt med WebSocket (visas när man trycker på "Ansluter")
static uint32_t wsLastAt = 0, wsTries = 0;
static long practicePlanItem = 0;      // planens moment vars övning pågår (bockas av när övningen är klar)
static long pendingDoneId = 0;
static String cheerSay;                  // peppen att läsa upp efter applåderna
static uint32_t cheerSayAt = 0;         // planens moment som väntar på "Klarmarkera?"
// ---- WiFi: nätverket som valts på skärmen sparas i Preferences och går före config.h
static String wifiSsidSaved();
static String wifiPassSaved();
static std::vector<ui::WifiNet> wifiNets;
static bool wifiScanning = false, wifiManual = false;
static String wifiPick;                 // nätverket vars lösenord skrivs nu
static String wifiTrySsid, wifiTryPass; // försöket som pågår (sparas först när det lyckats)
static uint32_t wifiTryAt = 0;
static String wifiMsg = "";
static ui::Tone wifiMsgTone = ui::Tone::Muted;
static String lastError;   // senaste felet från servern eller ett anrop – visas på startskärmen och i loggen

// ---------------------------------------------------------------- skärmen (LVGL)
// Allt som syns byggs i ui.cpp. Här finns bara tillståndet; redraw() bygger om den skärm som ändrats.
static int W = 1280, H = 720;
static lv_display_t* lvDisp = nullptr;
static bool touchDown = false, swallowTouch = false;
static int touchX = 0, touchY = 0;
static void redraw();
static void goToSleep();

// Skärmar: coachen (chatt med röst) eller Öva (kortlekar på skärmen)
enum class Screen { Coach, OvaList, OvaCard, HwList, HwDetail, Plan, Game, Wifi, Settings, Entry, Focus };
static Screen screen = Screen::OvaList;   // Tab5 startar på Öva
enum class Game { None, Explain, Exam, Match, Order };
static Game game = Game::None;

// Ljudvolym (sparas i enheten) och batteri
static Preferences prefs;
static int volume = PLUGGIS_VOLUME;
static int batteryLevel = -1;
static bool batteryCharging = false;

// ---------------------------------------------------------------- tillstånd
static WebSocketsClient ws;
static bool wsUp = false;
static bool audioOn = false;

enum class Mode { Coach, Card };
static Mode mode = Mode::Coach;
static String sayText = "Hej! Håll in Prata och säg vad du vill göra, eller tryck på Börja.";
static String heardText;
static bool thinking = false;
static uint32_t thinkingSince = 0;

static bool sessionActive = false;
static String sessionTask;
static int timerRemaining = 0, timerTotal = 0;
static uint32_t timerAt = 0;

static String cardFront, cardHint, cardBack;
static bool cardAnswered = false, cardCorrect = false;
static int cardBox = 0;

static int weekPoints = -1;
static String studentName;      // elevens namn från /api/chat/me (visas i statusrutan)
static bool readChoices = true;
static bool listenSkip = true;   // Lyssna med frågor: får eleven hoppa över frågorna (föräldern väljer)
// Pluggtid (minuter efter midnatt, -1 = okänd) och pluggdagar (bit 0 = måndag) – från /api/chat/me, sparas i Tab5.
// På batteri sover Tab5 och vaknar strax före påminnelsen; nära pluggtiden släcks bara skärmen.
static int studyMin = -1;
static int studyDaysMask = 0x7F;  // läs upp svarsalternativen i testprovet (admin) – hämtas från /api/chat/me
static bool pointsOn = false;    // poäng av/på för eleven (admin) – hämtas från /api/chat/me
static bool meLoaded = false;

// Inspelning (tryck-och-prata)
static constexpr uint32_t REC_RATE = 16000;
static constexpr size_t REC_MAX_SAMPLES = REC_RATE * 30;   // högst 30 s
static constexpr size_t REC_CHUNK = 800;                   // 50 ms per bit
static int16_t* recBuf = nullptr;                          // 44 byte wav-huvud + ljud, i PSRAM
static size_t recSamples = 0;
static bool recording = false;
static uint32_t recStarted = 0;

// Uppspelning: en kö med wav-meningar i seq-ordning
struct Clip {
  uint8_t* data;
  size_t len;
  int tag = -1;   // uppläsning av läxan: vilken mening
};
static std::deque<Clip> playQueue;
static Clip playing{nullptr, 0};
// Ljudet kommer i bitar (servern delar upp det, se "audioChunk" i hello): samla tills hela meningen finns
static uint8_t* incoming = nullptr;
static size_t incomingLen = 0, incomingFill = 0;
static constexpr int AUDIO_CHUNK = 8192;   // under bibliotekets gräns (15 kB per ram)

// Ljudeffekter: en liten melodi spelas ton för ton från loop() (på en egen kanal, så den inte avbryter talet)
struct Note { uint16_t f, ms; };
static const Note MEL_OK[] = {{523, 90}, {659, 90}, {784, 90}, {1047, 170}};   // mjukare, en oktav ner
static const Note MEL_BAD[] = {{466, 150}, {440, 150}, {415, 150}, {392, 380}};
static const Note MEL_DONE[] = {{392, 120}, {523, 120}, {659, 120}, {784, 200}, {659, 100}, {784, 380}};
static const Note MEL_TICK[] = {{880, 40}};
// Pluggis egen lugna starttrudelutt (spelas en gång när Tab5 är redo)
static void quietRestart();
static void powerOffNow();
static const Note MEL_HELLO[] = {{392, 220}, {494, 220}, {587, 260}, {0, 80}, {784, 520}};
static const Note* mel = nullptr;
static int melN = 0, melI = 0;
static uint32_t melNext = 0;
static void markActive();
static void playMelody(const Note* m, int n) { mel = m; melN = n; melI = 0; melNext = 0; }

// Applåder: många korta brusklappar som tonar in och ut, gjorda en gång (wav i PSRAM)
static uint8_t* applauseWav = nullptr;
static size_t applauseLen = 0;
static void playApplause() {
  const uint32_t rate = 16000, n = rate * 2.4;
  if (!applauseWav) {
    applauseLen = 44 + n * 2;
    applauseWav = (uint8_t*)heap_caps_malloc(applauseLen, MALLOC_CAP_SPIRAM | MALLOC_CAP_8BIT);
    if (!applauseWav) return;
    float* acc = (float*)heap_caps_malloc(n * sizeof(float), MALLOC_CAP_SPIRAM | MALLOC_CAP_8BIT);
    if (!acc) { free(applauseWav); applauseWav = nullptr; return; }
    memset(acc, 0, n * sizeof(float));
    for (int k = 0; k < 140; k++) {
      uint32_t start = esp_random() % (n - rate / 20);
      float env = fminf(1.0f, fminf(start / (rate * 0.3f), (n - start) / (rate * 0.7f)));
      uint32_t len = rate / 1000 * (8 + esp_random() % 12);
      float amp = (0.25f + (esp_random() % 100) / 280.0f) * env;
      for (uint32_t i = 0; i < len && start + i < n; i++)
        acc[start + i] += ((int32_t)(esp_random() % 2001) - 1000) / 1000.0f * amp * expf(-(float)i / (len / 4.0f));
    }
    int16_t* pcm = (int16_t*)(applauseWav + 44);
    float prev = 0;
    for (uint32_t i = 0; i < n; i++) {   // lite mjukare (enkel lågpass) och begränsat
      prev = prev * 0.35f + acc[i] * 0.65f;
      float v = fmaxf(-1.0f, fminf(1.0f, prev));
      pcm[i] = (int16_t)(v * 14000);
    }
    free(acc);
    auto le32 = [](uint8_t* p, uint32_t v) { p[0] = v; p[1] = v >> 8; p[2] = v >> 16; p[3] = v >> 24; };
    auto le16 = [](uint8_t* p, uint16_t v) { p[0] = v; p[1] = v >> 8; };
    memcpy(applauseWav, "RIFF", 4); le32(applauseWav + 4, 36 + n * 2); memcpy(applauseWav + 8, "WAVEfmt ", 8);
    le32(applauseWav + 16, 16); le16(applauseWav + 20, 1); le16(applauseWav + 22, 1); le32(applauseWav + 24, rate);
    le32(applauseWav + 28, rate * 2); le16(applauseWav + 32, 2); le16(applauseWav + 34, 16);
    memcpy(applauseWav + 36, "data", 4); le32(applauseWav + 40, n * 2);
  }
  M5.Speaker.playWav(applauseWav, applauseLen, 1, 6, false);   // egen kanal: avbryter inte talet
}

#define SFX_OK() playMelody(MEL_OK, 4)
#define SFX_BAD() playMelody(MEL_BAD, 4)
#define SFX_DONE() playMelody(MEL_DONE, 6)
static void pumpMelody() {
  if (!mel || melI >= melN || millis() < melNext) return;
  if (mel[melI].f) M5.Speaker.tone(mel[melI].f, mel[melI].ms, 7, false);   // f = 0: kort paus
  melNext = millis() + mel[melI].ms + 15;
  if (++melI >= melN) mel = nullptr;
}

// Uppläsning av frågor (Pluggis röst via servern, hämtas i bakgrundstråden)
static void showScreen(Screen s, bool force = false);
static void sayAloud(const String& text, const char* lang = "");
static void sayCardSide(const String& text);
static const char* langFrom(String t);
static bool looksSwedish(const String& in);
static const char* guessLang(const String& in);
static const char* deckGuessed = "";   // kortlekens språk enligt omröstning över korten
static void sayStop();
static int examSpoken = -1;
static void examSpeak();


static bool dirtyAll = true, dirtyMain = true, dirtyTimer = true, dirtyTop = true, dirtyOva = false;

// ---------------------------------------------------------------- text
/** Ersätter tecken som typsnittet inte har (emojis, långa streck …) med enkla motsvarigheter. */
static String clean(const char* s) {
  String out;
  if (!s) return out;
  const uint8_t* p = (const uint8_t*)s;
  while (*p) {
    uint32_t cp;
    int n;
    if (*p < 0x80) { cp = *p; n = 1; }
    else if ((*p & 0xE0) == 0xC0) { cp = *p & 0x1F; n = 2; }
    else if ((*p & 0xF0) == 0xE0) { cp = *p & 0x0F; n = 3; }
    else if ((*p & 0xF8) == 0xF0) { cp = *p & 0x07; n = 4; }
    else { p++; continue; }
    bool ok = true;
    for (int i = 1; i < n; i++) {
      if ((p[i] & 0xC0) != 0x80) { ok = false; break; }
      cp = (cp << 6) | (p[i] & 0x3F);
    }
    if (!ok) { p++; continue; }
    if (cp < 0x2000) {
      for (int i = 0; i < n; i++) out += (char)p[i];
    } else if (cp == 0x2013 || cp == 0x2014 || cp == 0x2212) out += '-';
    else if (cp == 0x2018 || cp == 0x2019) out += '\'';
    else if (cp == 0x201C || cp == 0x201D) out += '"';
    else if (cp == 0x2026) out += "...";
    else if (cp == 0x2713 || cp == 0x2714) out += "OK";
    // övrigt (emojis m.m.) hoppas över
    p += n;
  }
  out.trim();
  return out;
}

// ---------------------------------------------------------------- ljud
static void freeClip(Clip& c) {
  if (c.data) free(c.data);
  c = {nullptr, 0};
}

static void stopPlayback() {
  M5.Speaker.stop();
  freeClip(playing);
  for (auto& c : playQueue) free(c.data);
  playQueue.clear();
  if (incoming) free(incoming);
  incoming = nullptr;
  incomingLen = incomingFill = 0;
}

static void pumpPlayback() {
  if (recording) return;
  if (playing.data && !M5.Speaker.isPlaying(0)) freeClip(playing);
  if (!playing.data && !playQueue.empty()) {
    playing = playQueue.front();
    playQueue.pop_front();
    if (!M5.Speaker.playWav(playing.data, playing.len, 1, 0, true)) freeClip(playing);
  }
}

static void writeWavHeader(uint8_t* h, uint32_t dataBytes) {
  auto le32 = [](uint8_t* p, uint32_t v) { p[0] = v; p[1] = v >> 8; p[2] = v >> 16; p[3] = v >> 24; };
  auto le16 = [](uint8_t* p, uint16_t v) { p[0] = v; p[1] = v >> 8; };
  memcpy(h, "RIFF", 4); le32(h + 4, 36 + dataBytes); memcpy(h + 8, "WAVEfmt ", 8);
  le32(h + 16, 16); le16(h + 20, 1); le16(h + 22, 1); le32(h + 24, REC_RATE);
  le32(h + 28, REC_RATE * 2); le16(h + 32, 2); le16(h + 34, 16);
  memcpy(h + 36, "data", 4); le32(h + 40, dataBytes);
}

static int16_t* recSamplesPtr() { return recBuf + 22; }   // efter 44 byte huvud

static void answerByVoice(bool send);

static void startRecording() {
  if (recording || !recBuf) return;
  sayStop();
  stopPlayback();
  M5.Speaker.end();
  M5.Mic.begin();
  recSamples = 0;
  recording = true;
  recStarted = millis();
  ui::setTalking(true);   // knappen byggs inte om medan den hålls in
}

static void pumpRecording() {
  if (!recording) return;
  // Mic-klassen har två platser i kö: fyll på så länge det finns plats
  while (M5.Mic.isRecording() < 2 && recSamples + REC_CHUNK <= REC_MAX_SAMPLES) {
    if (!M5.Mic.record(recSamplesPtr() + recSamples, REC_CHUNK, REC_RATE)) break;
    recSamples += REC_CHUNK;
  }
}

static void sendJson(JsonDocument& doc) {
  if (!wsUp) return;
  String s;
  serializeJson(doc, s);
  ws.sendTXT(s);
}

static void stopRecording(bool send) {
  if (!recording) return;
  recording = false;
  while (M5.Mic.isRecording()) delay(1);
  M5.Mic.end();
  M5.Speaker.begin();
  M5.Speaker.setVolume(volume);
  M5.Speaker.setChannelVolume(7, 110);   // effektljuden (pling) lägre än talet
  ui::setTalking(false);
  if (screen != Screen::Coach) { answerByVoice(send); return; }
  uint32_t ms = millis() - recStarted;
  if (!send || ms < 400 || recSamples < REC_RATE / 4) {
    if (send) { sayText = "Håll in knappen medan du pratar."; dirtyMain = true; }
    return;
  }
  if (!wsUp) { sayText = "Inte ansluten till Pluggis just nu."; dirtyMain = true; return; }
  uint32_t bytes = recSamples * 2;
  writeWavHeader((uint8_t*)recBuf, bytes);
  ws.sendBIN((uint8_t*)recBuf, 44 + bytes);
  thinking = true;
  thinkingSince = millis();
  heardText = "";
  dirtyMain = true;
}

// ---------------------------------------------------------------- protokoll
static void sendButton(const char* gesture) {
  if (!wsUp) { sayText = "Inte ansluten till Pluggis just nu. Vänta lite och försök igen."; thinking = false; dirtyMain = true; return; }
  JsonDocument doc;
  doc["type"] = "button";
  doc["button"] = "main";
  doc["gesture"] = gesture;
  sendJson(doc);
  thinking = true;
  thinkingSince = millis();
  dirtyMain = true;
}

static void onText(const char* json, size_t len) {
  JsonDocument doc;
  if (deserializeJson(doc, json, len)) return;
  String type = doc["type"] | "";

  if (type == "hello_ack") {
    audioOn = doc["audio"] | false;
    Serial.printf("[pluggis] ansluten, ljud %s\n", audioOn ? "på" : "av (ingen ljudtjänst)");
  } else if (type == "thinking") {
    thinking = true;
    thinkingSince = millis();
    dirtyMain = true;
  } else if (type == "heard") {
    heardText = clean(doc["text"] | "");
    dirtyMain = true;
  } else if (type == "say" || type == "reminder") {
    if (asleep) { asleep = false; M5.Display.setBrightness(cfg.bright); dirtyAll = true; }
    lastActivity = millis();
    thinking = false;
    sayText = clean(doc["text"] | "");
    if (mode == Mode::Card && cardAnswered) mode = Mode::Coach;
    if (type == "reminder" && (screen == Screen::OvaList || screen == Screen::HwList || screen == Screen::Plan)) showScreen(Screen::Coach);
    if (type == "reminder") {
      M5.Speaker.tone(880, 150);
      delay(180);
      M5.Speaker.tone(1320, 200);
      M5.Display.setBrightness(255);
    }
    dirtyMain = true;
  } else if (type == "audio") {
    if (incoming) free(incoming);
    incomingLen = doc["bytes"] | 0;
    incomingFill = 0;
    incoming = incomingLen && !recording
        ? (uint8_t*)heap_caps_malloc(incomingLen, MALLOC_CAP_SPIRAM | MALLOC_CAP_8BIT) : nullptr;
  } else if (type == "timer") {
    timerRemaining = doc["remainingSeconds"] | 0;
    timerTotal = doc["totalSeconds"] | timerTotal;
    timerAt = millis();
    if (doc["task"].is<const char*>()) sessionTask = clean(doc["task"].as<const char*>());
    if (!sessionActive) { sessionActive = true; dirtyAll = true; }
    dirtyTimer = true;
  } else if (type == "session") {
    String state = doc["state"] | "";
    bool was = sessionActive;
    sessionActive = state == "started";
    if (doc["task"].is<const char*>()) sessionTask = clean(doc["task"].as<const char*>());
    if (sessionActive && doc["minutes"].is<int>()) {
      timerTotal = timerRemaining = doc["minutes"].as<int>() * 60;
      timerAt = millis();
    }
    if (state == "time_up") { M5.Speaker.tone(660, 300); }
    if (was != sessionActive) dirtyAll = true;
  } else if (type == "card") {
    if (screen != Screen::Coach) return;
    mode = Mode::Card;
    thinking = false;
    cardFront = clean(doc["front"] | "");
    cardHint = clean(doc["hint"] | "");
    cardBack = "";
    cardAnswered = false;
    dirtyMain = true;
  } else if (type == "card_answer") {
    if (screen != Screen::Coach) return;
    mode = Mode::Card;
    cardBack = clean(doc["back"] | "");
    cardCorrect = doc["correct"] | false;
    cardBox = doc["box"] | 0;
    cardAnswered = true;
    dirtyMain = true;
  } else if (type == "celebrate") {
    bool big = doc["dayDone"] | false;
    int leftN = doc["leftItems"] | 0, leftMin = doc["leftMinutes"] | 0;
    // svenska här – label() i ui översätter (även "Kvar idag: {0} moment, {1} min")
    std::string left = big ? std::string("Allt för idag är klart!")
                           : "Kvar idag: " + std::to_string(leftN) + " moment, " + std::to_string(leftMin) + " min";
    String task = clean(doc["task"] | "");
    String cheer = clean(doc["cheer"] | "");   // emoji o.d. som typsnittet saknar tas bort
    cheer.trim();
    if (asleep) { asleep = false; M5.Display.setBrightness(cfg.bright); }
    markActive();
    ui::celebrate(big ? "Dagens plan klar!" : "Bra jobbat!", std::string(task.c_str()), left, big, std::string(cheer.c_str()));
    playApplause();   // rutan står kvar tills eleven trycker
    // Peppen läses upp med coachens röst när applåderna klingat av
    cheerSay = cheer;
    cheerSayAt = cheer.length() ? millis() + 2400 : 0;
  } else if (type == "points") {
    int delta = doc["delta"] | 0;
    if (doc["weekTotal"].is<int>()) weekPoints = doc["weekTotal"].as<int>();
    if (delta > 0 && pointsOn) ui::toast("+" + std::to_string(delta) + " p");
    dirtyTop = true;
    if (screen != Screen::Coach) dirtyOva = true;
  } else if (type == "open_practice") {
    // Coachen öppnar en övning: gå till Öva och starta den där
    practicePlanItem = 0;   // coachen startade övningen, inte planen
    pendingKind = doc["kind"] | "quiz";
    pendingHw = doc["homeworkId"] | 0L;
    pendingPractice = true;
  } else if (type == "take_photo") {
    thinking = false;
    sayText = "Kameran på skärmen kommer snart. Fota med telefonen i Pluggis-appen så länge.";
    dirtyMain = true;
  } else if (type == "error") {
    String msg = doc["message"] | "";
    Serial.printf("[pluggis] fel från servern: %s\n", msg.c_str());
    lastError = msg;
    if (!booting && msg.length()) ui::toast(std::string("Servern: ") + msg.c_str());
    thinking = false;
    dirtyMain = true;
  }
}

static void onBinary(uint8_t* data, size_t len) {
  if (!incoming || recording || screen != Screen::Coach) return;
  size_t n = len > incomingLen - incomingFill ? incomingLen - incomingFill : len;
  memcpy(incoming + incomingFill, data, n);
  incomingFill += n;
  if (incomingFill >= incomingLen) {
    playQueue.push_back({incoming, incomingLen});
    incoming = nullptr;
    incomingLen = incomingFill = 0;
    if (thinking) { thinking = false; dirtyMain = true; }
  }
}

static void onWs(WStype_t type, uint8_t* payload, size_t length) {
  switch (type) {
    case WStype_CONNECTED: {
      wsLast = "ansluten";
      wsLastAt = millis();
      Serial.printf("[pluggis] ansluten till %s:%d som %s\n", cfg.host.c_str(), cfg.port, cfg.device.c_str());
      wsUp = true;
      dirtyTop = true;
      JsonDocument doc;
      doc["type"] = "hello";
      doc["audio"] = true;
      doc["audioFormat"] = "wav";
      doc["audioChunk"] = AUDIO_CHUNK;   // ljudet i små bitar, 16 kHz mono
      sendJson(doc);
      break;
    }
    case WStype_DISCONNECTED:
      wsTries++;
      wsLast = wsUp ? String("tappade kopplingen") : String("kom inte fram") + (length ? String(": ") + String((const char*)payload).substring(0, length) : String());
      wsLastAt = millis();
      if (wsUp) Serial.println("[pluggis] frånkopplad, försöker igen");
      else Serial.printf("[pluggis] får ingen WebSocket mot %s:%d%s\n", cfg.host.c_str(), cfg.port,
                         WiFi.status() == WL_CONNECTED ? "" : " (inget WiFi)");
      wsUp = false;
      thinking = false;
      dirtyTop = dirtyMain = true;
      break;
    case WStype_TEXT:
      onText((const char*)payload, length);
      break;
    case WStype_BIN:
      onBinary(payload, length);
      break;
    case WStype_ERROR:
      wsLast = String("fel") + (length ? String(": ") + String((const char*)payload).substring(0, length) : String());
      wsLastAt = millis();
      Serial.printf("[pluggis] WebSocket-fel: %s\n", wsLast.c_str());
      break;
    default:
      break;
  }
}


// ---------------------------------------------------------------- Öva: kortlekar på skärmen
// Samma API som elevchatten (?deviceId= väljer elev). Flerval och lucktext med alternativ trycker man på;
// vanliga kort vänds med "Visa svar" och man säger själv om man kunde. Tiden räknas som övning.

struct DeckInfo {
  long id;
  String name;
  String subject;
  int cards, due;
  long homeworkId;
};
static std::vector<DeckInfo> decks;
// "Ny övning": välj läxa/prov och gör ett snabbquiz eller en lucktext av materialet (som i appen)
struct MakeHw {
  long id;
  String label;      // "Prov: Glosförhör kap 3" (för titlar i övningarna)
  String title, subject, due;
  bool test = false, startNow = false;
  bool language = false;   // språk/glosor: Glosförhör i Öva
};
// Senast: det som gjordes sist, för "Kör igen"
static String lastText, lastFocus;
static int lastKind = -1;
static long lastHw = 0;
static void setLast(int kind, const String& result);
static int daysUntil(const String& iso);
static String dateLabel(const String& iso);
static uint32_t subjectColor(const String& subject, const String& title);
static std::vector<MakeHw> makeList;
static int makeIdx = 0;
static const char* MK_LABELS[6] = {"Snabbquiz", "Lucktext", "Förklara", "Testprov", "Matcha par", "Rätt ordning"};
static std::vector<long> allDeckIds, allDeckHw;
// Fokus: delområden i vald läxa ("Siffror 1–100", "Veckodagar" …) – välj ett eller Allt
static std::vector<String> mkTopics;
static long mkTopicsFor = -1;
static int mkBookQs = 0;        // bokens egna frågor i vald läxa
static bool examBook = false;   // nästa testprov: bara bokens frågor
static int mkFocus = 0;   // 0 = Allt
static int mkCount = 0;   // antal frågor just den här gången: 0 = standard (förälderns val), annars 10/15/20
static String currentFocus() { return mkFocus > 0 && mkFocus <= (int)mkTopics.size() ? mkTopics[mkFocus - 1] : String(); }   // alla kortlekar och deras läxa – för Matcha par
static String makeBusy;
static bool decksLoaded = false;
static String ovaMessage;

static DeckInfo cur;
static long cardId = 0;
static String qFront, qBack, qHint;
static std::vector<String> options;
static int correctIdx = -1, chosen = -1;
static bool revealed = false, noMoreCards = false, practiceAnyway = false;
static int answered = 0, rightCount = 0;
static std::vector<String> deckBacks;   // svaren på lekens kort – blir felaktiga alternativ
static String spokenAnswer;
static bool isLanguageDeck();
static bool isLanguageText(String t);
static bool oralDeck = false, oralNext = false;   // muntligt glosförhör: ordet sägs, eleven svarar på svenska
static String jsonEscape(const String& t);
static int voiceVerdict = -1;           // 1 låter rätt, 0 låter fel
static constexpr int ROUND = 10;

static String practiceId;
static uint32_t practiceActive = 0, lastTouchAt = 0, lastActiveTick = 0;

// Medan ett långt anrop väntar (Claude gör frågor) får skärmen leva vidare: en egen task ritar LVGL så att
// kugghjulet och snurran rör sig. Huvudloopen rör inte LVGL under tiden (den väntar i anropet).
static volatile bool lvPump = false;
static SemaphoreHandle_t lvPumpLock = nullptr;
static void lvPumpTask(void*) {
  for (;;) {
    if (lvPump && lvPumpLock && xSemaphoreTake(lvPumpLock, 0) == pdTRUE) {
      if (lvPump) lv_timer_handler();
      xSemaphoreGive(lvPumpLock);
    }
    vTaskDelay(pdMS_TO_TICKS(25));
  }
}
struct LvPump {
  bool on;
  explicit LvPump(bool want) : on(want && lvPumpLock) { if (on) lvPump = true; }
  ~LvPump() {
    if (!on) return;
    lvPump = false;
    xSemaphoreTake(lvPumpLock, portMAX_DELAY);   // vänta tills tasken ritat klart
    xSemaphoreGive(lvPumpLock);
    ui::clearActions();                          // tryck under väntan gäller inte
  }
};

static int api(const char* method, const String& path, const String& body, JsonDocument* out, uint32_t timeoutMs = 10000) {
  if (WiFi.status() != WL_CONNECTED) return -1;
  LvPump pump(timeoutMs >= 30000);
  NetClient net;
  HTTPClient http;
  String url = baseUrl() + path +
               (path.indexOf('?') < 0 ? "?" : "&") + "deviceId=" + cfg.device.c_str();
  if (!http.begin(net.get(cfg.tls), url)) return -1;
  http.setTimeout(timeoutMs);
  http.addHeader("X-Pluggis-Token", cfg.auth.c_str());
  http.addHeader("Content-Type", "application/json");
  int code = strcmp(method, "GET") == 0 ? http.GET() : http.sendRequest(method, body);
  if (code <= 0 || code >= 400) {
    String what = code <= 0 ? String("ingen kontakt med ") + baseUrl() + " (" + http.errorToString(code) + ")"
                : code == 401 || code == 403 ? String("nekad (") + String(code) + ") – kolla elevkoden under Inställningar"
                : String("svarade ") + String(code);
    Serial.printf("[pluggis] %s %s: %s\n", method, path.c_str(), what.c_str());
    lastError = String(method) + " " + path + ": " + what;
  }
  if (code > 0 && out) {
    String resp = http.getString();
    if (resp.length()) deserializeJson(*out, resp);
  }
  http.end();
  return code;
}

/** Serverns förklaring ({"error": "..."}), t.ex. att Claudes gräns är nådd och när den släpper – annars fallback. */
static String serverError(JsonDocument& doc, const String& fallback) {
  const char* e = doc["error"] | (const char*)nullptr;
  return e && *e ? clean(e) : fallback;
}

static void loadDecks() {
  decks.clear();   // kortlekar sparas inte längre – varje övning görs ny
  ovaMessage = "";
  long selected = makeIdx < (int)makeList.size() ? makeList[makeIdx].id : 0;
  makeList.clear();
  JsonDocument hw;
  if (api("GET", "/api/homework", "", &hw) == 200) {
    for (JsonObject x : hw.as<JsonArray>()) {
      String kind = x["kind"] | "";
      if (kind == "OTHER") continue;
      MakeHw m;
      m.id = x["id"] | 0L;
      m.title = clean(x["title"] | "");
      m.subject = clean(x["subject"] | "");
      m.due = x["dueDate"] | "";
      m.test = kind == "TEST";
      if (m.test && m.due.length() && daysUntil(m.due) < 0) continue;   // provet har varit
      m.label = String(m.test ? "Prov: " : "Läxa: ") + m.title;
      m.language = isLanguageText(m.subject + " " + m.title);
      makeList.push_back(m);
    }
  }
  // Datum först (utan datum sist)
  std::stable_sort(makeList.begin(), makeList.end(), [](const MakeHw& a, const MakeHw& b) {
    String da = a.due.length() ? a.due : String("9999"), db = b.due.length() ? b.due : String("9999");
    return da < db;
  });
  // "börja nu": längre fram (mer än en vecka) men har moment i planen de närmaste dagarna
  JsonDocument plan;
  if (api("GET", "/api/plan/upcoming?days=3", "", &plan) == 200) {
    for (JsonObject it : plan.as<JsonArray>()) {
      long hid = it["homeworkId"] | 0L;
      for (auto& m : makeList) if (m.id == hid && m.due.length() && daysUntil(m.due) > 7) m.startNow = true;
    }
  }
  makeIdx = 0;
  for (size_t i = 0; i < makeList.size(); i++) if (makeList[i].id == selected) makeIdx = i;
  allDeckIds.clear();
  allDeckHw.clear();
  for (auto& d : decks) { allDeckIds.push_back(d.id); allDeckHw.push_back(d.homeworkId); }
  if (decks.size() > 6) decks.resize(6);
  if (makeList.empty()) ovaMessage = "Inga läxor eller prov att öva på just nu. Lägg till en i Pluggis-appen.";
  decksLoaded = true;
}

static void practiceEnd();
static bool focusCountsTime();
static String jsonEscape(const String& s);
static String practiceWhat;   // vad övningen heter och vilken läxa – skickas med när den avslutas
static long practiceHw = 0;

static void practiceBegin() {
  if (practiceId.length()) practiceEnd();   // en övning åt gången
  // Går fokustimern (ett vanligt pass, inte ett övningspass) räknar den redan tiden – annars blir det dubbelt
  if (focusCountsTime()) { practiceActive = 0; return; }
  JsonDocument doc;
  String name = cur.name;
  name.replace("\"", "'");
  name.replace("\\", "/");
  String body = String("{\"what\":\"") + (name.startsWith("Lyssnar") ? "" : "Kort: ") + name + "\"" + (cur.homeworkId ? ",\"homeworkId\":" + String(cur.homeworkId) : "") + "}";
  body.replace("\n", " ");
  practiceId = api("POST", "/api/practice/start", body, &doc) == 200 ? String((const char*)(doc["id"] | "")) : "";
  // Skickas med igen vid slutet, så att tiden räknas även om servern startats om under tiden
  practiceWhat = (name.startsWith("Lyssnar") ? String() : String("Kort: ")) + name;
  practiceWhat.replace("\n", " ");
  practiceHw = cur.homeworkId;
  practiceActive = 0;
  lastTouchAt = lastActiveTick = millis();
}

static void practiceEnd() {
  if (!practiceId.length()) return;
  JsonDocument r;
  String id = practiceId;
  practiceId = "";
  String endBody = "{\"activeSeconds\":" + String(practiceActive) + ",\"what\":\"" + jsonEscape(practiceWhat) + "\"" +
                   (practiceHw ? ",\"homeworkId\":" + String(practiceHw) : String()) + "}";
  if (api("POST", "/api/practice/" + id + "/end", endBody, &r) == 200) {
    int min = r["minutes"] | 0;
    Serial.printf("[pluggis] övningstid: %u s aktiv, %d min räknades\n", (unsigned)practiceActive, min);
    if (min > 0 && lastText.length() && !lastText.endsWith(" min")) { lastText += " · " + String(min) + " min"; dirtyOva = true; }
  }
  practiceActive = 0;
}

static void nextCard() {
  chosen = -1;
  revealed = false;
  spokenAnswer = "";
  voiceVerdict = -1;
  options.clear();
  correctIdx = -1;
  if (answered >= ROUND) {
    noMoreCards = true;
    SFX_DONE();
    setLast(oralDeck ? 2 : cur.name.startsWith("Lucktext") || cur.name.indexOf("Lucktext") >= 0 ? 1 : 0, String(rightCount) + " av " + String(answered) + " rätt");
    return;
  }
  for (int attempt = 0; attempt < 2; attempt++) {
    JsonDocument doc;
    int code = api("GET", "/api/flashcards/decks/" + String(cur.id) + "/next?announce=false&practiceAnyway=" +
                   (practiceAnyway ? "true" : "false"), "", &doc);
    if (code == 200) {
      cardId = doc["id"] | 0L;
      qFront = clean(doc["front"] | "");
      qBack = clean(doc["back"] | "");
      qHint = clean(doc["hint"] | "");
      JsonArray wrong = doc["wrongOptions"].as<JsonArray>();
      if (!wrong.isNull() && wrong.size() > 0) {
        options.push_back(qBack);
        for (JsonVariant w : wrong) {
          if (options.size() >= 4) break;
          options.push_back(clean(w.as<const char*>()));
        }
        for (int i = options.size() - 1; i > 0; i--) std::swap(options[i], options[esp_random() % (i + 1)]);
        for (int i = 0; i < (int)options.size(); i++) if (options[i] == qBack) correctIdx = i;
      }
      // Inga egna felaktiga svar: ta tre svar från andra kort i leken (om svaren är korta)
      if (!oralDeck && options.empty() && qBack.length() && qBack.length() <= (isLanguageDeck() ? 120 : 70)) {
        std::vector<String> pool;
        for (auto& b : deckBacks)
          if (b != qBack && b.length() <= 90 && std::find(pool.begin(), pool.end(), b) == pool.end()) pool.push_back(b);
        if (pool.size() >= 2) {
          for (int i = pool.size() - 1; i > 0; i--) std::swap(pool[i], pool[esp_random() % (i + 1)]);
          options.push_back(qBack);
          for (size_t i = 0; i < pool.size() && options.size() < 4; i++) options.push_back(pool[i]);
          for (int i = options.size() - 1; i > 0; i--) std::swap(options[i], options[esp_random() % (i + 1)]);
          for (int i = 0; i < (int)options.size(); i++) if (options[i] == qBack) correctIdx = i;
        }
      }
      noMoreCards = false;
      sayCardSide(qFront);
      return;
    }
    if (code == 404 && !practiceAnyway) { practiceAnyway = true; continue; }
    break;
  }
  noMoreCards = true;
}

static void grade(bool correct) {
  answered++;
  if (correct) rightCount++;
  api("POST", "/api/flashcards/cards/" + String(cardId) + "/grade?quiet=true",
      correct ? "{\"correct\":true}" : "{\"correct\":false}", nullptr);
}

static void openDeck(const DeckInfo& d) {
  cur = d;
  oralDeck = oralNext;
  oralNext = false;
  answered = rightCount = 0;
  practiceAnyway = d.due == 0;
  screen = Screen::OvaCard;
  dirtyAll = true;
  redraw();   // direkt, innan korten hämtas
  practiceBegin();
  deckBacks.clear();
  JsonDocument all;
  if (api("GET", "/api/flashcards/decks/" + String(d.id) + "/cards", "", &all) == 200)
    for (JsonObject c : all.as<JsonArray>()) { String b = clean(c["back"] | ""); if (b.length()) deckBacks.push_back(b); }
  // Språket i leken: räkna vad korten (som inte är svenska) ser ut att vara
  {
    int votes[4] = {0, 0, 0, 0};
    const char* names[4] = {"es", "de", "fr", "en"};
    for (auto& b : deckBacks) {
      if (looksSwedish(b)) continue;
      const char* g = guessLang(b);
      for (int i = 0; i < 4; i++) if (!strcmp(g, names[i])) votes[i]++;
    }
    int bi = 0;
    for (int i = 1; i < 4; i++) if (votes[i] > votes[bi]) bi = i;
    deckGuessed = votes[bi] >= 2 ? names[bi] : "";
  }
  nextCard();
  dirtyAll = true;
}

static void loadHomework();
static void loadPlan();
static void listenStop(bool save);

static void showScreen(Screen s, bool force) {
  if (s == screen && !force) return;
  if (screen == Screen::OvaCard || screen == Screen::Game) practiceEnd();
  if (screen == Screen::Game) game = Game::None;
  if (screen == Screen::HwDetail) listenStop(true);
  if (recording) stopRecording(false);
  if (s != Screen::Coach) stopPlayback();
  sayStop();
  screen = s;
  if (s == Screen::OvaList || s == Screen::HwList || s == Screen::Plan) {
    decksLoaded = false;
    dirtyAll = true;
    redraw();   // "Hämtar …"
    if (s == Screen::OvaList) loadDecks();
    else if (s == Screen::HwList) loadHomework();
    else loadPlan();
  }
  dirtyAll = true;
}


/** Språk (glosor): rösten (svensk KB-Whisper) hör inte spanska ord bra – där trycker man i stället. */
static bool isLanguageText(String t) {
  t.toLowerCase();
  const char* words[] = {"spansk", "engelsk", "fransk", "tysk", "språk", "sprak", "glos", "italiensk", "kinesisk", "english", "español", "espanol",
                         "spanish", "french", "german", "italian", "chinese", "vocabulary", "language"};
  for (auto w : words) if (t.indexOf(w) >= 0) return true;
  return false;
}
static bool isLanguageDeck() { return isLanguageText(cur.subject + " " + cur.name); }

/** Språket i en språk-kortlek: "es", "de", "fr", "en" – annars "". */
static const char* langFrom(String t) {
  t.toLowerCase();
  if (t.indexOf("spansk") >= 0 || t.indexOf("españ") >= 0 || t.indexOf("espan") >= 0) return "es";
  if (t.indexOf("tysk") >= 0 || t.indexOf("deutsch") >= 0) return "de";
  if (t.indexOf("fransk") >= 0) return "fr";
  if (t.indexOf("engelsk") >= 0 || t.indexOf("english") >= 0) return "en";
  return "";
}
/** Gissar språket på en icke-svensk text: tecken (ñ ¿ ß ç …) och vanliga småord. */
static const char* guessLang(const String& in) {
  String t = " " + in + " ";
  t.toLowerCase();
  for (const char* p : {".", ",", "!", "?", ";", ":", "\"", "(", ")"}) t.replace(p, " ");
  auto words = [&](std::initializer_list<const char*> ws) {
    int n = 0;
    for (auto w : ws) { String k = String(" ") + w + " "; int i = 0; while ((i = t.indexOf(k, i)) >= 0) { n++; i += k.length() - 1; } }
    return n;
  };
  auto chars = [&](std::initializer_list<const char*> cs) { int n = 0; for (auto c : cs) if (t.indexOf(c) >= 0) n += 3; return n; };
  int es = chars({"ñ", "¿", "¡"}) + words({"el", "la", "los", "las", "un", "una", "que", "y", "es", "por", "para", "con", "muy", "soy", "estoy", "tengo", "hola", "gracias", "de", "del", "mi", "tu", "su"});
  int de = chars({"ß"}) + words({"der", "die", "das", "und", "ist", "ich", "nicht", "mit", "ein", "eine", "zu", "sie", "wir", "auf", "für", "bin", "habe"});
  int fr = chars({"ç", "œ", "è", "ê", "à", "ù"}) + words({"le", "les", "et", "est", "je", "vous", "une", "pour", "avec", "pas", "ne", "bonjour", "merci", "des", "du", "au", "nous", "suis"});
  int en = words({"the", "and", "is", "are", "you", "of", "to", "with", "this", "that", "it", "have", "has", "was", "what", "my", "your"});
  int best = std::max(std::max(es, de), std::max(fr, en));
  if (best == 0) return "";
  return best == es ? "es" : best == de ? "de" : best == fr ? "fr" : "en";
}

// Kortlekens språk: ämnet/namnet, annars det som flest kort i leken ser ut att vara (räknas när leken öppnas)
static const char* deckLang() {
  const char* l = langFrom(cur.subject + " " + cur.name);
  return *l ? l : deckGuessed;
}

/** Ser texten svensk ut? (å/ä/ö eller vanliga svenska småord) */
static bool looksSwedish(const String& in) {
  String t = " " + in + " ";
  t.toLowerCase();
  if (t.indexOf("å") >= 0 || t.indexOf("ä") >= 0 || t.indexOf("ö") >= 0 || t.indexOf("Å") >= 0 || t.indexOf("Ä") >= 0 || t.indexOf("Ö") >= 0) return true;
  const char* words[] = {" och ", " att ", " jag ", " är ", " en ", " ett ", " det ", " med ", " för ", " inte ", " som ", " har ", " vi ", " du ", " han ", " hon ", " min ", " vad "};
  for (auto w : words) if (t.indexOf(w) >= 0) return true;
  return false;
}

/** Läs upp en text från ett kort: utländsk röst för den utländska sidan i språk-kortlekar. */
static void sayCardSide(const String& text) {
  // Språk-kortlek: alltid språkets röst, även de svenska delarna
  const char* lang = deckLang();
  if (*lang) { sayAloud(text, lang); return; }
  sayAloud(text, looksSwedish(text) ? "" : guessLang(text));
}

/** Gör om till små bokstäver utan skiljetecken, för att jämföra ett talat svar med kortets. */
static String normalize(const String& in) {
  String s = in;
  s.toLowerCase();
  s.replace("Å", "å"); s.replace("Ä", "ä"); s.replace("Ö", "ö");
  String out;
  for (size_t i = 0; i < s.length(); i++) {
    char c = s[i];
    if (c == '.' || c == ',' || c == '!' || c == '?' || c == ':' || c == ';' || c == '"' || c == '\'' || c == '(' || c == ')' || c == '-') c = ' ';
    if (c == ' ' && (out.endsWith(" ") || !out.length())) continue;
    out += c;
  }
  out.trim();
  return out;
}

static int judge(const String& said, const String& answer) {
  String a = normalize(said), b = normalize(answer);
  if (!a.length() || !b.length()) return -1;
  if (a.indexOf(b) >= 0 || (a.length() >= 3 && b.indexOf(a) >= 0)) return 1;
  // andel av svarets ord (längre än 2 tecken) som sades
  int words = 0, hits = 0, start = 0;
  while (start <= (int)b.length()) {
    int sp = b.indexOf(' ', start);
    String w = b.substring(start, sp < 0 ? b.length() : sp);
    if (w.length() > 2) { words++; if (a.indexOf(w) >= 0) hits++; }
    if (sp < 0) break;
    start = sp + 1;
  }
  return words && hits * 10 >= words * 6 ? 1 : 0;
}

/** Glosförhöret: "hunden / en hund" – något av svaren räcker, med eller utan en/ett/att framför. */
static String withoutArticle(const String& in) {
  String t = normalize(in);
  for (const char* a : {"en ", "ett ", "att ", "den ", "det ", "de "})
    if (t.startsWith(a)) { t = t.substring(strlen(a)); break; }
  return t;
}
static int judgeVocab(const String& said, const String& back) {
  String b = back;
  b.replace(" eller ", "/");
  b.replace(",", "/");
  b.replace(";", "/");
  String s = withoutArticle(said);
  bool any = false;
  int start = 0;
  while (true) {
    int sl = b.indexOf('/', start);
    String alt = b.substring(start, sl < 0 ? b.length() : sl);
    alt.trim();
    if (alt.length()) {
      any = true;
      String a = withoutArticle(alt);
      if (a.length() && (s == a || judge(s, a) == 1 || judge(said, alt) == 1)) return 1;
    }
    if (sl < 0) break;
    start = sl + 1;
  }
  return any ? 0 : -1;
}

/** Inspelningen på ett kort: skicka till servern (KB-Whisper), visa vad som hördes och rätt svar. */
static void gameVoice(const String& said);
static void gameBusy(const String& what);

/** Skickar inspelningen till servern (lokal KB-Whisper) och ger tillbaka texten. */
static String transcribeRecording() {
  uint32_t bytes = recSamples * 2;
  writeWavHeader((uint8_t*)recBuf, bytes);
  String said;
  if (WiFi.status() == WL_CONNECTED) {
    NetClient net;
    HTTPClient http;
    String url = baseUrl() + "/api/speech/transcribe?deviceId=" + cfg.device.c_str();
    if (http.begin(net.get(cfg.tls), url)) {
      http.setTimeout(20000);
      http.addHeader("X-Pluggis-Token", cfg.auth.c_str());
      http.addHeader("Content-Type", "audio/wav");
      int code = http.POST((uint8_t*)recBuf, 44 + bytes);
      if (code == 200) {
        JsonDocument doc;
        if (!deserializeJson(doc, http.getString())) said = clean(doc["text"] | "");
      }
      http.end();
    }
  }
  return said;
}

static void answerByVoice(bool send) {
  uint32_t ms = millis() - recStarted;
  bool ok = send && ms >= 400 && recSamples >= REC_RATE / 4;
  if (screen == Screen::Game) {
    if (!ok) { dirtyOva = true; return; }
    gameBusy("Lyssnar på vad du sa ...");
    gameVoice(transcribeRecording());
    return;
  }
  if (!ok || screen != Screen::OvaCard) { dirtyOva = true; return; }
  spokenAnswer = "...";
  dirtyOva = true;
  redraw();
  String said = transcribeRecording();
  spokenAnswer = said.length() ? said : "(hörde inget – visa svaret och bedöm själv)";
  voiceVerdict = !said.length() ? -1 : oralDeck ? judgeVocab(said, qBack) : judge(said, qBack);
  revealed = true;
  if (voiceVerdict == 1) SFX_OK();
  dirtyOva = true;
}


/** Pluggis (Claude) gör frågorna av läxans material – tar en stund – och övningen startar direkt. */
static void makeQuiz(long homeworkId, const char* mode) {
  bool vocab = strcmp(mode, "vocab") == 0;
  makeBusy = vocab ? "Pluggis plockar ut glosorna ...\n\nDet kan ta en halv minut."
           : strcmp(mode, "cloze") == 0 ? "Pluggis gör en lucktext av materialet ...\n\nDet kan ta en halv minut."
                                        : "Pluggis gör ett snabbquiz av materialet ...\n\nDet kan ta en halv minut.";
  dirtyOva = true;
  redraw();
  JsonDocument doc;
  String focus = mkTopicsFor == homeworkId ? currentFocus() : String();
  int code = api("POST", "/api/flashcards/quiz", "{\"homeworkId\":" + String(homeworkId) + ",\"mode\":\"" + mode +
                 "\",\"count\":" + String(mkCount) + (focus.length() ? ",\"focus\":\"" + jsonEscape(focus) + "\"" : String()) + "}", &doc, 120000);
  makeBusy = "";
  if (code == 422 && vocab) {
    ovaMessage = clean(doc["error"] | "Hittade inga glosor i läxan.") + "\n\nLägg till ett foto på glosorna i Pluggis-appen.";
    dirtyOva = true;
    return;
  }
  if (code != 200) {
    ovaMessage = serverError(doc, String("Det gick inte att göra frågor just nu (") + code + "). Tryck för att försöka igen.");
    dirtyOva = true;
    return;
  }
  JsonObject deck = doc["deck"].is<JsonObject>() ? doc["deck"].as<JsonObject>() : doc.as<JsonObject>();
  DeckInfo d;
  d.id = deck["id"] | 0L;
  d.name = clean(deck["name"] | "Snabbquiz");
  d.subject = clean(deck["subject"] | "");
  d.cards = 10;
  d.due = 10;
  d.homeworkId = homeworkId;
  d.name = String(vocab ? "Glosförhör: " : strcmp(mode, "cloze") == 0 ? "Lucktext: " : "Snabbquiz: ") + d.name;
  oralNext = vocab;
  lastHw = homeworkId;
  lastFocus = focus;
  if (!d.id) { loadDecks(); dirtyOva = true; return; }
  openDeck(d);
}


// ---------------------------------------------------------------- Förklara, Testprov, Matcha par, Rätt ordning
// Samma övningar som i appen. Förklara och skrivfrågor i Testprovet besvaras med rösten (KB-Whisper).
static long gameHw = 0;
static String gameTitle, gameMsg, gameHeard;
static bool gameDone = false;
static uint32_t gWrongUntil = 0;
static int gWrongA = -1, gWrongB = -1;

// Förklara
static String exId, exConcept, exReply;
static std::vector<String> exCovered, exMissing;
// Testprov
struct ExamQ { int n; String type, question; std::vector<String> choices; };
static String examId;
static std::vector<ExamQ> examQs;
static std::vector<String> examAns;
static int examI = 0, examPoints = 0, examMax = 0, examPct = 0;
static std::vector<String> examReview;
struct ExamMiss { String question, yours, right; bool open; };
static std::vector<ExamMiss> examMisses;   // det som blev fel, med rätt svar
// Matcha par
struct Pair { String a, b; };
static std::vector<Pair> pairs;
static std::vector<int> rightOrder;
static std::vector<bool> matched;
static int selL = -1;
static uint32_t matchStart = 0;
// Rätt ordning
struct Seq { String title, prompt, why; std::vector<String> steps; };
static std::vector<Seq> seqs;
static int seqI = 0, placed = 0;
static std::vector<int> shownSteps;

static void gameBusy(const String& what) {
  gameMsg = what;
  dirtyOva = true;
  redraw();
}


static void gameDoneReport(const char* kind) {
  api("POST", "/api/games/done", String("{\"kind\":\"") + kind + "\",\"what\":\"" + jsonEscape(gameTitle) + "\"}", nullptr);
}

static void explainApply(JsonDocument& doc) {
  exId = (const char*)(doc["id"] | exId.c_str());
  if (doc["concept"].is<const char*>()) exConcept = clean(doc["concept"]);
  exReply = clean(doc["reply"] | "");
  gameDone = doc["done"] | false;
  exCovered.clear();
  exMissing.clear();
  for (JsonVariant v : doc["covered"].as<JsonArray>()) exCovered.push_back(clean(v.as<const char*>()));
  for (JsonVariant v : doc["missing"].as<JsonArray>()) exMissing.push_back(clean(v.as<const char*>()));
}

static void startGame(int which, long hw, const String& title) {
  game = which == 2 ? Game::Explain : which == 3 ? Game::Exam : which == 4 ? Game::Match : Game::Order;
  gameHw = hw;
  gameTitle = title;
  gameDone = false;
  gameHeard = "";
  screen = Screen::Game;
  dirtyAll = true;
  bool book = examBook && game == Game::Exam;
  examBook = false;
  String focus = mkTopicsFor == hw && !book ? currentFocus() : String();
  String focusJson = book ? String(",\"mode\":\"book\"")
                          : focus.length() ? ",\"focus\":\"" + jsonEscape(focus) + "\"" : String();
  lastHw = hw;
  lastFocus = focus;
  if (focus.length()) gameTitle = focus + " · " + title;
  cur.name = String(MK_LABELS[which]) + ": " + (focus.length() ? focus + " · " : "") + title;
  cur.homeworkId = hw;
  JsonDocument doc;
  if (game == Game::Explain) {
    gameBusy("Pluggis väljer ett begrepp ur materialet ...");
    int code = api("POST", "/api/explain/start", "{\"homeworkId\":" + String(hw) + focusJson + "}", &doc, 120000);
    gameMsg = code == 200 ? "" : serverError(doc, "Det gick inte att starta just nu (" + String(code) + ").");
    if (code == 200) explainApply(doc);
  } else if (game == Game::Exam) {
    gameBusy(book ? "Pluggis gör bokens frågor till ett prov ..." : "Pluggis gör ett testprov av materialet ...\n\nDet kan ta en minut.");
    int code = api("POST", "/api/exam/start", "{\"homeworkId\":" + String(hw) + ",\"count\":" + String(mkCount) + focusJson + "}", &doc, 180000);
    gameMsg = code == 200 ? "" : serverError(doc, "Det gick inte att göra ett testprov just nu (" + String(code) + ").");
    examQs.clear();
    examAns.clear();
    examI = 0;
    examId = (const char*)(doc["id"] | "");
    for (JsonObject q : doc["questions"].as<JsonArray>()) {
      ExamQ e{q["n"] | 0, q["type"] | "choice", clean(q["question"] | ""), {}};
      for (JsonVariant c : q["choices"].as<JsonArray>()) e.choices.push_back(clean(c.as<const char*>()));
      examQs.push_back(e);
      examAns.push_back("");
    }
    if (code == 200 && examQs.empty()) gameMsg = "Testprovet blev tomt – prova igen.";
  } else if (game == Game::Match) {
    gameBusy("Pluggis gör par av materialet ...");
    pairs.clear();
    JsonDocument qd;
    String body = "{\"homeworkId\":" + String(hw) + ",\"mode\":\"quiz\",\"count\":10" + focusJson + "}";
    if (api("POST", "/api/flashcards/quiz", body, &qd, 120000) == 200) {
      long deckId = qd["deck"]["id"] | 0L;
      JsonDocument cards;
      if (deckId && api("GET", "/api/flashcards/decks/" + String(deckId) + "/cards", "", &cards) == 200) {
        for (JsonObject c : cards.as<JsonArray>()) {
          String a2 = clean(c["front"] | ""), b2 = clean(c["back"] | "");
          a2.replace("___", "...");
          if (a2.length() && b2.length() && a2.length() <= 80 && b2.length() <= 60) pairs.push_back({a2, b2});
        }
      }
    }
    for (int i = pairs.size() - 1; i > 0; i--) std::swap(pairs[i], pairs[esp_random() % (i + 1)]);
    // Fokus: kort som nämner delområdets ord först
    if (focus.length()) {
      std::vector<String> fw;
      String f = focus;
      f.toLowerCase();
      int st = 0;
      while (st <= (int)f.length()) {
        int sp = f.indexOf(' ', st);
        String w = f.substring(st, sp < 0 ? f.length() : sp);
        if (w.length() > 3) fw.push_back(w);
        if (sp < 0) break;
        st = sp + 1;
      }
      std::stable_partition(pairs.begin(), pairs.end(), [&](const Pair& p) {
        String t = p.a + " " + p.b;
        t.toLowerCase();
        for (auto& w : fw) if (t.indexOf(w) >= 0) return true;
        return false;
      });
    }
    // Variation: kort som var med de senaste gångerna hamnar sist
    static std::vector<String> recentMatch;
    std::stable_partition(pairs.begin(), pairs.end(), [](const Pair& p) {
      return std::find(recentMatch.begin(), recentMatch.end(), p.a) == recentMatch.end();
    });
    if (pairs.size() > 5) pairs.resize(5);
    for (auto& p : pairs) recentMatch.insert(recentMatch.begin(), p.a);
    if (recentMatch.size() > 15) recentMatch.resize(15);
    gameMsg = pairs.size() < 3 ? "Pluggis hittade inte tillräckligt med par i materialet. Prova Snabbquiz." : "";
    rightOrder.clear();
    for (size_t i = 0; i < pairs.size(); i++) rightOrder.push_back(i);
    for (int i = rightOrder.size() - 1; i > 0; i--) std::swap(rightOrder[i], rightOrder[esp_random() % (i + 1)]);
    matched.assign(pairs.size(), false);
    selL = -1;
    matchStart = millis();
  } else {
    gameBusy("Pluggis gör ordningar ur materialet ...");
    int code = api("POST", "/api/games/order", "{\"homeworkId\":" + String(hw) + focusJson + "}", &doc, 120000);
    seqs.clear();
    for (JsonObject q : doc["sequences"].as<JsonArray>()) {
      Seq sq{clean(q["title"] | ""), clean(q["prompt"] | ""), clean(q["why"] | ""), {}};
      for (JsonVariant st : q["steps"].as<JsonArray>()) sq.steps.push_back(clean(st.as<const char*>()));
      if (sq.steps.size() >= 2) seqs.push_back(sq);
    }
    gameMsg = code != 200 ? serverError(doc, "Det gick inte just nu (" + String(code) + ").") : seqs.empty() ? "Hittade inget att ordna i materialet." : "";
    seqI = 0;
  }
  if (game == Game::Order && !seqs.empty()) {
    placed = 0;
    shownSteps.clear();
    for (size_t i = 0; i < seqs[0].steps.size(); i++) shownSteps.push_back(i);
    for (int i = shownSteps.size() - 1; i > 0; i--) std::swap(shownSteps[i], shownSteps[esp_random() % (i + 1)]);
  }
  if (!gameMsg.length()) practiceBegin();
  examSpoken = -1;
  if (!gameMsg.length()) {
    if (game == Game::Explain) sayAloud(exReply);
    else if (game == Game::Order) sayAloud(seqs[0].title + ". " + seqs[0].prompt);
    else if (game == Game::Exam) examSpeak();
  }
  dirtyAll = true;
}

static void gameVoice(const String& said) {
  gameMsg = "";
  gameHeard = said;
  if (!said.length()) { gameHeard = "(hörde inget – försök igen)"; dirtyOva = true; return; }
  if (game == Game::Explain) {
    gameBusy("Pluggis tänker ...");
    JsonDocument doc;
    int code = api("POST", "/api/explain/" + exId + "/answer", "{\"text\":\"" + jsonEscape(said) + "\"}", &doc, 60000);
    gameMsg = "";
    if (code == 200) explainApply(doc);
    else exReply = "Det gick inte att skicka just nu. Försök igen.";
    if (gameDone) { SFX_DONE(); gameDoneReport("explain"); setLast(2, "klart"); }
    sayAloud(exReply);
  } else if (game == Game::Exam && examI < (int)examQs.size()) {
    examAns[examI] = said;
  }
  dirtyOva = true;
}

static void examSpeak() {
  if (game != Game::Exam || gameDone || examI >= (int)examQs.size() || examSpoken == examI) return;
  examSpoken = examI;
  auto& q = examQs[examI];
  String t = q.question;
  const char* l = langFrom(gameTitle);
  if (*l) { sayAloud(t, l); return; }   // språkprov: allt med språkets röst
  if (q.choices.size() >= 2 && readChoices) {
    const char* letters[] = {"A", "B", "C", "D"};
    for (size_t i = 0; i < q.choices.size() && i < 4; i++) t += String(". ") + letters[i] + ": " + q.choices[i];
  }
  sayAloud(t);
}

static void examSubmit() {
  gameBusy("Pluggis rättar provet ...");
  JsonDocument body;
  JsonObject a = body["answers"].to<JsonObject>();
  for (size_t i = 0; i < examQs.size(); i++) a[String(examQs[i].n)] = examAns[i];
  String json;
  serializeJson(body, json);
  JsonDocument doc;
  int code = api("POST", "/api/exam/" + examId + "/submit", json, &doc, 120000);
  gameMsg = "";
  gameDone = true;
  if (code != 200) { gameMsg = serverError(doc, "Det gick inte att rätta just nu (" + String(code) + ")."); return; }
  SFX_DONE();
  examPoints = doc["points"] | 0;
  setLast(3, String((int)(doc["percent"] | 0)) + " %");
  examMax = doc["maxPoints"] | 0;
  examPct = doc["percent"] | 0;
  examReview.clear();
  for (JsonVariant v : doc["review"].as<JsonArray>()) examReview.push_back(clean(v.as<const char*>()));
  examMisses.clear();
  for (JsonObject it : doc["items"].as<JsonArray>()) {
    if ((it["points"] | 0) >= (it["max"] | 1)) continue;
    String q = String((int)(it["n"] | 0)) + ". " + clean(it["question"] | "");
    String yours = clean(it["yourAnswer"] | "");
    yours.trim();
    examMisses.push_back({q, yours.length() ? yours : String("–"), clean(it["answer"] | ""), String(it["type"] | "") == "open"});
  }
}

static void gameExit() {
  if (recording) stopRecording(false);
  practiceEnd();
  game = Game::None;
  screen = Screen::Coach;
  showScreen(Screen::OvaList);
}

// ---------------------------------------------------------------- Läxor och plan
static String dateLabel(const String& iso);   // "Idag", "Imorgon", "Fredag 28/11"

struct HwInfo {
  long id;
  String title, subject, kind, due, about;
  long listenMat;
  int listenSent;
};
static std::vector<HwInfo> hws;
static HwInfo hwCur;
static std::vector<HwInfo> planHws;   // läxorna bakom planens moment (för att kunna läsa upp dem)
static Screen hwBackTo = Screen::HwList;   // vart Tillbaka går från en läxa (Läxor eller Plan)

// Uppläsning av läxans material, mening för mening (som en ljudbok), sparar var man är på läxan
struct Sent {
  long matId;
  int idx;   // mening inom materialet
  String text;
};
static std::vector<Sent> sents;
static std::vector<String> chapterLabel;
static std::vector<long> chapterIds;
static std::vector<int> chapterPage;     // första sidan i boken för varje del (0 = okänt)
static std::vector<int> chapterPageTo;   // sista sidan (samma som första, eller t.ex. 183 för uppslaget 182–183)
static int listenEnd = -1;             // läs bara upp hit (meningens index, ej med); -1 = till slutet
static long readingPlanItem = 0;       // planens moment som läses upp just nu (bockas av när sidorna är klara)

/** Övningen ett moment i planen gäller ("Gör ett snabbquiz" → "quiz"), eller tom. Samma namn som open_practice. */
static String exerciseFor(const String& task) {
  String t = task;
  t.toLowerCase();
  // Svenska och engelska (elever som använder Pluggis på engelska)
  if (t.indexOf("testprov") >= 0 || t.indexOf("mock test") >= 0) return "exam";
  if (t.indexOf("öva i pluggis") >= 0 || t.indexOf("blandade övningar") >= 0 || t.indexOf("övningspass") >= 0
      || t.indexOf("practice session") >= 0 || t.indexOf("practise in pluggis") >= 0 || t.indexOf("practice in pluggis") >= 0) return "mix";
  if (t.indexOf("glosförhör") >= 0 || t.indexOf("förhör glosorna") >= 0 || t.indexOf("muntligt förhör") >= 0
      || t.indexOf("vocabulary quiz") >= 0) return "vocab";
  if (t.indexOf("snabbquiz") >= 0 || t.indexOf("quiz") >= 0) return "quiz";
  if (t.indexOf("lucktext") >= 0 || t.indexOf("fill in the gap") >= 0) return "cloze";
  if (t.indexOf("förklara för pluggis") >= 0 || t.indexOf("förklara i pluggis") >= 0 || t.indexOf("explain to pluggis") >= 0) return "explain";
  if (t.indexOf("matcha par") >= 0 || t.indexOf("matcha") >= 0 || t.indexOf("match pairs") >= 0) return "match";
  if (t.indexOf("rätt ordning") >= 0 || t.indexOf("right order") >= 0) return "order";
  return "";
}
/** Uppgifter i boken/häftet (görs på papper) – inte en övning i Pluggis. */
static bool isBookwork(const String& task) {
  String t = task;
  t.toLowerCase();
  for (const char* w : {"uppgift", "övningsbok", "arbetsbok", "häfte", "skriv ", "räkna ", "exercises in", "workbook"})
    if (t.indexOf(w) >= 0) return true;
  return false;
}

static int listenPos = 0, fetchPos = 0, nowPlaying = -1, sinceSave = 0;
// Nästa mening hämtas i en egen tråd, så att skärmen svarar på tryck medan den laddas
static SemaphoreHandle_t fetchLock = nullptr;
static volatile int fetchGen = 0;          // ökas vid paus/hopp – gamla hämtningar kastas
static int fetchWantIdx = -1, fetchWantGen = -1;
static String fetchWantText, fetchWantLang;
static void fetchReset();
static uint8_t* fetchedBuf = nullptr;
static size_t fetchedLen = 0;
static int fetchedIdx = -1, fetchedGen = -1, fetchedCode = 0;
static bool listening = false, listenDone = false;
static uint32_t listenWaitingSince = 0;   // när ljudet senast tog slut utan att nästa mening fanns

// Lyssna med frågor: två korta frågor efter varje avsnitt (varje sida, och i långa sidor ca var 300:e ord).
// Frågorna görs av servern för upp till 12 avsnitt i taget, innan uppläsningen går vidare.
struct ListenQ {
  String question, answer;
  std::vector<String> choices;
};
static bool withQ = false, qMode = false, qBusy = false;
static std::vector<int> qStops;            // meningen (index i sents) som avslutar ett avsnitt
static std::vector<char> qAsked, qTried;   // per avsnitt: frågorna ställda / frågorna begärda
static std::map<int, std::vector<ListenQ>> listenQs;   // avsnittets sista mening → frågor
static std::vector<ListenQ> qList;          // frågorna just nu
static int qI = 0, qPick = -1;
static uint32_t qPickAt = 0;

// Plan: en dag i taget
struct PlanRow {
  long id, hwId;
  String date, task, subject, type;
  int minutes;
  bool done;
  int pageFrom, pageTo;   // "Läs s. 40–45" → 40, 45 (0 = inga sidor i texten)
};

/** Övningen för en rad i planen: namnet i texten, annars blandade övningar för övnings- och repetitionsmoment. */
static String planExercise(const PlanRow& r) {
  String k = exerciseFor(r.task);
  if (k.length() || !r.hwId) return k;
  if ((r.type == "PRACTICE" || r.type == "REVIEW") && !isBookwork(r.task)) return "mix";
  return "";
}

/** Läsmoment: typen READ, eller en rad som börjar med "Lyssna" (äldre planer kan ha fel typ). */
static bool isReadRow(const PlanRow& r) {
  if (r.type == "READ") return true;
  String t = r.task;
  t.toLowerCase();
  return t.startsWith("lyssna");
}

/** Sidorna i ett läsmoment: "s. 40–45", "sid 40-45", "sidan 12", "sidorna 3 och 4", "Läs 182–187". */
static void parsePages(const String& task, int& from, int& to) {
  from = to = 0;
  String t = task;
  t.toLowerCase();
  int at = -1;
  // "Läs 182–187" utan "s.", och engelska: "Read p. 40–45", "pages 12 to 14"
  for (const char* key : {"sidorna", "sidan", "sid.", "sid ", "s. ", "s.", "läs ", "pages ", "page ", "pp. ", "p. ", "p.", "read "}) {
    int k = t.indexOf(key);
    // bara om en siffra följer (annars "concepts." osv.)
    if (k >= 0) {
      int d = k + strlen(key);
      while (d < (int)t.length() && t[d] == ' ') d++;
      if (d < (int)t.length() && t[d] >= '0' && t[d] <= '9') { at = k + strlen(key); break; }
    }
  }
  if (at < 0) return;
  auto num = [&](int& i) {
    while (i < (int)t.length() && (t[i] == ' ' || t[i] == '\xA0')) i++;
    int v = 0, start = i;
    while (i < (int)t.length() && t[i] >= '0' && t[i] <= '9') v = v * 10 + (t[i++] - '0');
    return i > start ? v : 0;
  };
  int i = at;
  from = num(i);
  if (!from) return;
  to = from;
  // "–" (en dash, 3 byte i UTF-8), "-", "till" eller "och" före sista sidan
  String rest = t.substring(i, i + 8);
  int skip = rest.startsWith("-") ? 1 : rest.startsWith("\xE2\x80\x93") ? 3 : rest.startsWith(" - ") ? 3
           : rest.startsWith(" till ") ? 6 : rest.startsWith(" och ") ? 5
           : rest.startsWith(" to ") ? 4 : rest.startsWith(" and ") ? 5 : 0;
  if (skip) {
    int j = i + skip;
    int v = num(j);
    if (v >= from) to = v;
  }
}

static std::vector<PlanRow> planRows;
static std::vector<String> planDays;
static int planDay = 0;
static std::vector<int> planShown;

static int apiBinary(const String& path, const String& body, uint8_t** out, size_t* outLen) {
  *out = nullptr;
  *outLen = 0;
  if (WiFi.status() != WL_CONNECTED) return -1;
  NetClient net;
  HTTPClient http;
  String url = baseUrl() + path +
               (path.indexOf('?') < 0 ? "?" : "&") + "deviceId=" + cfg.device.c_str();
  if (!http.begin(net.get(cfg.tls), url)) return -1;
  http.setTimeout(15000);
  http.addHeader("X-Pluggis-Token", cfg.auth.c_str());
  http.addHeader("Content-Type", "application/json");
  int code = http.POST(body);
  if (code == 200) {
    int len = http.getSize();
    if (len <= 0) {
      // utan Content-Length: läs tills servern stänger (högst 4 MB)
      size_t cap = 512 * 1024, got = 0;
      uint8_t* buf = (uint8_t*)heap_caps_malloc(cap, MALLOC_CAP_SPIRAM | MALLOC_CAP_8BIT);
      WiFiClient* st = http.getStreamPtr();
      uint32_t t0 = millis();
      while (buf && millis() - t0 < 15000 && (st->connected() || st->available())) {
        size_t avail = st->available();
        if (!avail) { delay(2); continue; }
        if (got + avail > cap) {
          if (cap >= 4 * 1024 * 1024) break;
          uint8_t* bigger = (uint8_t*)heap_caps_realloc(buf, cap * 2, MALLOC_CAP_SPIRAM | MALLOC_CAP_8BIT);
          if (!bigger) break;
          buf = bigger;
          cap *= 2;
        }
        got += st->readBytes(buf + got, std::min(avail, cap - got));
      }
      if (buf && got > 44) { *out = buf; *outLen = got; }
      else if (buf) free(buf);
    } else if (len < 4 * 1024 * 1024) {
      uint8_t* buf = (uint8_t*)heap_caps_malloc(len, MALLOC_CAP_SPIRAM | MALLOC_CAP_8BIT);
      WiFiClient* st = http.getStreamPtr();
      size_t got = 0;
      uint32_t t0 = millis();
      while (buf && got < (size_t)len && millis() - t0 < 15000) {
        size_t avail = st->available();
        if (avail) got += st->readBytes(buf + got, std::min(avail, (size_t)len - got));
        else delay(2);
      }
      if (buf && got == (size_t)len) { *out = buf; *outLen = len; }
      else if (buf) free(buf);
    }
  }
  http.end();
  return code;
}

static String jsonEscape(const String& t) {
  String o;
  for (size_t i = 0; i < t.length(); i++) {
    char c = t[i];
    if (c == '"' || c == '\\') { o += '\\'; o += c; }
    else if (c == '\n' || c == '\r' || c == '\t') o += ' ';
    else o += c;
  }
  return o;
}

static HwInfo hwFromJson(JsonObject x) {
  HwInfo h;
  h.id = x["id"] | 0L;
  h.title = clean(x["title"] | "");
  h.subject = clean(x["subject"] | "");
  h.kind = x["kind"] | "";
  h.due = x["dueDate"] | "";
  h.about = clean(x["content"].is<const char*>() ? x["content"].as<const char*>() : (x["description"] | ""));
  h.listenMat = x["listenMaterialId"] | 0L;
  h.listenSent = x["listenSentence"] | 0;
  return h;
}

static void loadHomework() {
  hws.clear();
  ovaMessage = "";
  JsonDocument doc;
  int code = api("GET", "/api/homework", "", &doc);
  if (code != 200) { ovaMessage = "Kunde inte hämta läxorna (" + String(code) + ")."; decksLoaded = true; return; }
  for (JsonObject x : doc.as<JsonArray>()) {
    HwInfo h = hwFromJson(x);
    // passerade (datumet har varit) visas inte – de ligger kvar i appen och föräldravyn
    if (h.id && !(h.due.length() && daysUntil(h.due) < 0)) hws.push_back(h);
  }
  std::stable_sort(hws.begin(), hws.end(), [](const HwInfo& a, const HwInfo& b) {
    return (a.due.length() ? a.due : String("9999")) < (b.due.length() ? b.due : String("9999"));
  });
  if (hws.empty()) ovaMessage = "Inga läxor eller prov just nu.";
  decksLoaded = true;
}

/** Delar texten i meningar som läses upp en i taget (korta slås ihop, högst ~280 tecken). */
static void splitSentences(const String& text, long matId) {
  String cur;
  int idx = 0;
  auto push = [&](String t) {
    t.trim();
    if (!t.length()) return;
    if (cur.length() && cur.length() + t.length() < 280 && cur.length() < 120) cur += " " + t;
    else { if (cur.length()) sents.push_back({matId, idx++, cur}); cur = t; }
  };
  String part;
  for (size_t i = 0; i < text.length(); i++) {
    char c = text[i];
    part += c == '\n' ? ' ' : c;
    bool end = (c == '.' || c == '!' || c == '?') && (i + 1 >= text.length() || text[i + 1] == ' ' || text[i + 1] == '\n');
    if (end || c == '\n' && part.length() > 60 || part.length() > 260) { push(part); part = ""; }
  }
  push(part);
  if (cur.length()) sents.push_back({matId, idx++, cur});
}

static int wordsIn(const String& t) {
  int n = 0;
  bool in = false;
  for (size_t i = 0; i < t.length(); i++) {
    bool sp = t[i] == ' ' || t[i] == '\n' || t[i] == '\t';
    if (!sp && !in) n++;
    in = !sp;
  }
  return n;
}

/** Var uppläsningen pausar för frågor: efter varje sida, och i långa sidor ca var 300:e ord (inte en kort svans). */
static void computeStops() {
  qStops.clear();
  listenQs.clear();
  withQ = qMode = qBusy = false;
  std::vector<int> words(sents.size());
  for (size_t i = 0; i < sents.size(); i++) words[i] = wordsIn(sents[i].text);
  int w = 0;
  for (size_t i = 0; i < sents.size(); i++) {
    bool last = i + 1 == sents.size() || sents[i + 1].matId != sents[i].matId;
    int rest = 0;
    for (size_t j = i + 1; !last && j < sents.size() && sents[j].matId == sents[i].matId && rest < 80; j++) rest += words[j];
    w += words[i];
    if ((last && w >= 40) || (!last && w >= 300 && rest >= 80)) { qStops.push_back(i); w = 0; }
    if (last) w = 0;
  }
  qAsked.assign(qStops.size(), 0);
  qTried.assign(qStops.size(), 0);
}

static void openHomework(const HwInfo& h) {
  hwCur = h;
  screen = Screen::HwDetail;
  sents.clear();
  chapterLabel.clear();
  chapterIds.clear();
  chapterPage.clear();
  chapterPageTo.clear();
  listenEnd = -1;
  readingPlanItem = 0;
  listening = listenDone = false;
  listenPos = fetchPos = 0;
  nowPlaying = -1;
  dirtyAll = true;
  redraw();
  JsonDocument doc;
  if (api("GET", "/api/homework/" + String(h.id) + "/material", "", &doc) == 200) {
    std::vector<JsonObject> mats;
    for (JsonObject m : doc.as<JsonArray>()) if (m["text"].is<const char*>() && strlen(m["text"].as<const char*>()) > 2) mats.push_back(m);
    // Boksidans tryckta nummer (bookPage) om det är känt, annars ordningen i uppladdningen (page)
    std::sort(mats.begin(), mats.end(), [](JsonObject a, JsonObject b) {
      int pa = a["bookPage"] | (a["page"] | 100000), pb = b["bookPage"] | (b["page"] | 100000);
      return pa != pb ? pa < pb : (a["id"] | 0L) < (b["id"] | 0L);
    });
    for (auto& m : mats) {
      long id = m["id"] | 0L;
      int bookPage = m["bookPage"] | 0;
      int bookPageTo = m["bookPageTo"] | bookPage;
      chapterIds.push_back(id);
      chapterPage.push_back(bookPage);
      chapterPageTo.push_back(bookPageTo);
      chapterLabel.push_back(!bookPage ? "Del " + String(chapterIds.size())
                             : bookPageTo > bookPage ? "Sida " + String(bookPage) + "–" + String(bookPageTo) : "Sida " + String(bookPage));
      splitSentences(clean(m["text"].as<const char*>()), id);
    }
  }
  // Fortsätt där eleven slutade
  for (size_t i = 0; i < sents.size(); i++)
    if (sents[i].matId == hwCur.listenMat && sents[i].idx == hwCur.listenSent) { listenPos = i; break; }
  fetchPos = listenPos;
  computeStops();
  dirtyAll = true;
}

static int chapterOf(int pos) {
  if (pos < 0 || pos >= (int)sents.size()) return chapterIds.size() - 1;
  for (size_t c = 0; c < chapterIds.size(); c++) if (chapterIds[c] == sents[pos].matId) return c;
  return 0;
}

static void listenSave() {
  sinceSave = 0;
  String body;
  if (listenDone || listenPos >= (int)sents.size()) body = "{\"materialId\":null,\"sentence\":0}";
  else body = "{\"materialId\":" + String(sents[listenPos].matId) + ",\"sentence\":" + String(sents[listenPos].idx) + "}";
  api("PUT", "/api/homework/" + String(hwCur.id) + "/listen", body, nullptr);
}

static void listenStop(bool save) {
  if (!listening) return;
  listening = false;
  if (qMode) { qMode = false; sayStop(); }
  fetchReset();
  stopPlayback();
  fetchPos = listenPos;
  nowPlaying = -1;
  if (save) listenSave();
  practiceEnd();
}

/** Nästa avsnitt framåt vars frågor inte ställts än (index i qStops), eller -1. */
static int nextStop() {
  for (size_t k = 0; k < qStops.size(); k++) if (qStops[k] >= listenPos && !qAsked[k]) return k;
  return -1;
}

/** Frågorna för de närmaste avsnitten (högst 12) i ett anrop. Uppläsningen väntar under tiden. */
static void loadListenQuestions() {
  int from = nextStop();
  if (from < 0 || qTried[from]) return;
  JsonDocument req;
  JsonArray chunks = req["chunks"].to<JsonArray>();
  int end = listenEnd >= 0 ? listenEnd : (int)sents.size();
  for (size_t k = from; k < qStops.size() && chunks.size() < 12 && qStops[k] < end; k++) {
    qTried[k] = 1;
    int first = k > 0 ? qStops[k - 1] + 1 : 0;
    if (first < 0 || sents[first].matId != sents[qStops[k]].matId)   // avsnittet börjar på sidans första mening
      for (first = qStops[k]; first > 0 && sents[first - 1].matId == sents[qStops[k]].matId; first--) {}
    String text;
    for (int i = first; i <= qStops[k]; i++) text += sents[i].text + " ";
    JsonObject c = chunks.add<JsonObject>();
    c["key"] = String(qStops[k]);
    c["text"] = text;
  }
  if (!chunks.size()) return;
  String body;
  serializeJson(req, body);
  qBusy = true;
  dirtyOva = true;
  redraw();
  ui::waiting("Pluggis gör frågor", "om det du ska lyssna på");
  JsonDocument doc;
  int code = api("POST", "/api/homework/" + String(hwCur.id) + "/listen-questions", body, &doc, 120000);
  qBusy = false;
  ui::waiting("");
  if (code != 200) {
    Serial.printf("[pluggis] lyssna med frågor: inga frågor (%d)\n", code);
    ovaMessage = "Kunde inte göra frågor just nu – uppläsningen fortsätter utan.";
    return;
  }
  int n = 0;
  for (JsonPair p : doc["questions"].as<JsonObject>()) {
    int stop = atoi(p.key().c_str());
    for (JsonObject q : p.value().as<JsonArray>()) {
      ListenQ lq;
      lq.question = clean(q["question"] | "");
      lq.answer = clean(q["answer"] | "");
      for (JsonVariant ch : q["choices"].as<JsonArray>()) lq.choices.push_back(clean(ch.as<const char*>()));
      if (lq.question.length() && lq.choices.size() >= 2 && lq.choices.size() <= 4) { listenQs[stop].push_back(lq); n++; }
    }
  }
  Serial.printf("[pluggis] lyssna med frågor: %d frågor till %d avsnitt\n", n, (int)chunks.size());
}

static void speakListenQ() {
  if (qI >= (int)qList.size()) return;
  auto& q = qList[qI];
  String t = q.question;
  if (readChoices) {
    const char* letters[] = {"A", "B", "C", "D"};
    for (size_t i = 0; i < q.choices.size() && i < 4; i++) t += String(". ") + letters[i] + ": " + q.choices[i];
  }
  sayAloud(t);
}

static void endListenQs() {
  qMode = false;
  qPick = -1;
  sayStop();
  stopPlayback();
  listenWaitingSince = 0;
  dirtyOva = true;
  if (listening && withQ) { int k = nextStop(); if (k >= 0 && !qTried[k]) loadListenQuestions(); }
}

/** Under frågorna: gå vidare en stund efter svaret (längre vid fel, så att eleven hinner se rätt svar). */
static void pumpListenQs() {
  if (qPick < 0) return;
  bool right = qList[qI].choices[qPick] == qList[qI].answer;
  if (millis() - qPickAt < (right ? 1500u : 3200u)) return;
  qI++;
  qPick = -1;
  if (qI >= (int)qList.size()) { endListenQs(); return; }
  speakListenQ();
  dirtyOva = true;
}

static void listenStart() {
  if (sents.empty()) return;
  if (listenDone) { listenDone = false; listenPos = 0; }
  if (withQ) {
    int k = nextStop();
    if (k >= 0 && !qTried[k]) loadListenQuestions();
  }
  fetchReset();
  stopPlayback();
  fetchPos = listenPos;
  listening = true;
  cur.name = "Lyssnar: " + hwCur.title;
  cur.homeworkId = hwCur.id;
  practiceBegin();
}

/** Anropas i loop(): hämta nästa mening medan den förra spelas, och håll reda på var vi är. */
/** Läsmomentet i planen är uppläst: bocka av det (ger poäng som vanligt). */
static void readingDone() {
  if (!readingPlanItem) return;
  if (api("POST", "/api/plan/items/" + String(readingPlanItem) + "/done", "", nullptr) == 200) {
    for (auto& r : planRows) if (r.id == readingPlanItem) r.done = true;
    SFX_DONE();
    ovaMessage = "Klart! Det är uppläst och bockat i planen.";
  }
  readingPlanItem = 0;
}

static void listenStart();

/** Ett läsmoment i planen: öppna läxans material och läs upp just de sidorna. */
static void openReading(const PlanRow& r, bool questions = false) {
  HwInfo h;
  bool found = false;
  for (auto& x : planHws) if (x.id == r.hwId) { h = x; found = true; }
  if (!found) return;
  openHomework(h);
  hwBackTo = Screen::Plan;
  if (sents.empty()) return;   // inget inläst material: läxans sida säger det
  auto firstSentence = [](size_t ch) {
    for (size_t i = 0; i < sents.size(); i++) if (sents[i].matId == chapterIds[ch]) return (int)i;
    return 0;
  };
  // Börja på momentets första sida i boken och sluta efter den sista. Finns inte sidorna bland det inlästa
  // materialet (eller saknas sidnummer) börjar uppläsningen från början.
  listenPos = 0;
  listenEnd = -1;
  int start = -1;
  // Första delen som täcker någon av momentets sidor (ett uppslag 181–182 täcker 182)
  if (r.pageFrom)
    for (size_t c = 0; c < chapterPage.size(); c++)
      if (chapterPage[c] && chapterPage[c] <= r.pageTo && chapterPageTo[c] >= r.pageFrom) { start = c; break; }
  if (start >= 0) {
    listenPos = firstSentence(start);
    for (size_t c = start + 1; c < chapterPage.size(); c++)
      if (chapterPage[c] > r.pageTo) { listenEnd = firstSentence(c); break; }
    if (listenEnd >= 0 && listenEnd <= listenPos) listenEnd = -1;
  }
  Serial.printf("[pluggis] läs %s: sidor %d–%d, %s\n", r.task.c_str(), r.pageFrom, r.pageTo,
                start >= 0 ? ("börjar på " + chapterLabel[start]).c_str() : "sidorna finns inte i materialet – börjar från början");
  listenDone = false;
  fetchPos = listenPos;
  readingPlanItem = r.id;
  withQ = questions;   // openHomework nollställer; "Med frågor" i planen slår på
  listenStart();
  dirtyOva = true;
}

static void pumpListening() {
  if (!listening) return;
  lastTouchAt = millis();   // lyssnande räknas som aktiv övningstid
  if (qMode) { pumpListenQs(); return; }
  int playingTag = playing.data ? playing.tag : -1;
  if (playingTag >= 0 && playingTag != nowPlaying) {
    nowPlaying = playingTag;
    listenPos = playingTag;
    if (++sinceSave >= 4) listenSave();
    dirtyOva = true;
  }
  int end = listenEnd >= 0 && listenEnd < (int)sents.size() ? listenEnd : sents.size();
  // Lyssna med frågor: läs bara fram till avsnittets slut, sedan frågorna
  int qk = withQ ? nextStop() : -1;
  bool qStopHere = qk >= 0 && qStops[qk] + 1 <= end;
  if (qStopHere) end = qStops[qk] + 1;
  if (qStopHere && !playing.data && playQueue.empty() && fetchPos >= end && fetchedIdx < 0) {
    qAsked[qk] = 1;
    auto it = listenQs.find(qStops[qk]);
    if (it != listenQs.end() && !it->second.empty()) {
      qList = it->second;
      qI = 0;
      qPick = -1;
      qMode = true;
      speakListenQ();
      dirtyOva = true;
    }
    return;
  }
  if (!playing.data && playQueue.empty() && fetchPos >= end && fetchedIdx < 0) {
    listening = false;
    if (end < (int)sents.size()) {
      // Sidorna i planens moment är upplästa: spara var eleven är och bocka av momentet
      listenPos = end;
      listenSave();
      practiceEnd();
      readingDone();
      listenEnd = -1;
      dirtyOva = true;
      return;
    }
    listenDone = true;
    listenPos = sents.size();
    listenSave();
    practiceEnd();
    readingDone();
    dirtyOva = true;
    return;
  }
  // Kommer inget ljud alls stannar uppläsningen med en förklaring i stället för att se ut att spela
  uint32_t& waitingSince = listenWaitingSince;
  if (playing.data || !playQueue.empty()) waitingSince = 0;
  else if (!waitingSince) waitingSince = millis();
  else if (millis() - waitingSince > 25000) {
    waitingSince = 0;
    listening = false;
    fetchReset();
    ovaMessage = "Får inget ljud från servern" + String(lastError.length() ? " (" + lastError + ")" : String()) + ". Tryck Spela igen.";
    Serial.printf("[pluggis] uppläsningen fick inget ljud på 25 s: %s\n", lastError.c_str());
    practiceEnd();
    dirtyOva = true;
    return;
  }
  xSemaphoreTake(fetchLock, portMAX_DELAY);
  // ett svar från en hämtning som inte längre gäller (paus, hopp) får inte stoppa nästa
  if (fetchedIdx >= 0 && fetchedGen != fetchGen) { if (fetchedBuf) free(fetchedBuf); fetchedBuf = nullptr; fetchedIdx = -1; }
  bool ready = fetchedIdx >= 0 && fetchedGen == fetchGen;
  uint8_t* buf = ready ? fetchedBuf : nullptr;
  size_t len = fetchedLen;
  int idx = fetchedIdx, code = fetchedCode;
  if (ready) { fetchedBuf = nullptr; fetchedIdx = -1; }
  bool idle = fetchWantIdx < 0 && fetchedIdx < 0;
  if (!ready && idle && playQueue.size() < 1 && fetchPos < end) {
    fetchWantIdx = fetchPos;
    fetchWantGen = fetchGen;
    fetchWantText = sents[fetchPos].text;
    {
      const char* l = langFrom(hwCur.subject + " " + hwCur.title);
      fetchWantLang = *l ? l : (looksSwedish(fetchWantText) ? "" : guessLang(fetchWantText));   // språkläxa: alltid språkets röst
    }
  }
  xSemaphoreGive(fetchLock);
  if (ready) {
    if (buf && idx == fetchPos) {
      Clip c{buf, len, idx};
      playQueue.push_back(c);
      fetchPos++;
    } else if (buf) {
      free(buf);
    } else {
      listening = false;
      ovaMessage = code == 503 ? "Uppläsningen är inte påslagen på servern." : "Uppläsningen stannade. Tryck Spela igen.";
      practiceEnd();
      dirtyOva = true;
    }
  }
}

// En fråga att läsa upp (vid sidan av läxans uppläsning)
static String sayWant, sayWantLang;
static int sayGen = 0, sayWantGen = -1, sayBufGen = -1;
static uint8_t* sayBuf = nullptr;
static size_t sayLen = 0;

static void fetchTask(void*) {
  for (;;) {
    int idx = -1, gen = -1;
    bool isSay = false;
    String text, lang;
    xSemaphoreTake(fetchLock, portMAX_DELAY);
    if (fetchWantIdx >= 0 && fetchedIdx < 0) { idx = fetchWantIdx; gen = fetchWantGen; text = fetchWantText; lang = fetchWantLang; fetchWantIdx = -1; }
    else if (sayWant.length()) { isSay = true; gen = sayWantGen; text = sayWant; lang = sayWantLang; sayWant = ""; }
    xSemaphoreGive(fetchLock);
    if (idx < 0 && !isSay) { vTaskDelay(pdMS_TO_TICKS(20)); continue; }
    uint8_t* buf;
    size_t len;
    String path = "/api/speech/preview?small=true";
    if (lang.length()) path += "&lang=" + lang;
    uint32_t t0 = millis();
    int code = apiBinary(path, "{\"text\":\"" + jsonEscape(text) + "\"}", &buf, &len);
    Serial.printf("[pluggis] uppläsning %s: kod %d, %u byte, %lu ms\n", isSay ? "fråga" : "mening", code, (unsigned)len,
                  (unsigned long)(millis() - t0));
    if (!buf) lastError = "uppläsning: kod " + String(code) + (code == 200 ? " men inget ljud" : "");
    xSemaphoreTake(fetchLock, portMAX_DELAY);
    if (isSay) {
      if (gen == sayGen && buf) { if (sayBuf) free(sayBuf); sayBuf = buf; sayLen = len; sayBufGen = gen; }
      else if (buf) free(buf);
    } else if (gen == fetchGen) { fetchedBuf = buf; fetchedLen = len; fetchedIdx = idx; fetchedGen = gen; fetchedCode = code; }
    else if (buf) free(buf);
    xSemaphoreGive(fetchLock);
  }
}

static void sayAloud(const String& text, const char* lang) {
  if (!text.length() || !fetchLock) return;
  String t = text;
  t.replace("___", " ... ");   // luckan blir en kort paus ("lucka" lät som "lycka" och störde)
  if (t.length() > 290) t = t.substring(0, 290);
  stopPlayback();
  xSemaphoreTake(fetchLock, portMAX_DELAY);
  sayGen++;
  sayWant = t;
  sayWantLang = lang ? lang : "";
  sayWantGen = sayGen;
  if (sayBuf) { free(sayBuf); sayBuf = nullptr; }
  xSemaphoreGive(fetchLock);
}

static void sayStop() {
  if (!fetchLock) return;
  xSemaphoreTake(fetchLock, portMAX_DELAY);
  sayGen++;
  sayWant = "";
  if (sayBuf) { free(sayBuf); sayBuf = nullptr; }
  xSemaphoreGive(fetchLock);
}

static void pumpSay() {
  if (!fetchLock || recording) return;
  xSemaphoreTake(fetchLock, portMAX_DELAY);
  uint8_t* buf = sayBuf && sayBufGen == sayGen ? sayBuf : nullptr;
  size_t len = sayLen;
  if (buf) sayBuf = nullptr;
  xSemaphoreGive(fetchLock);
  if (buf) { stopPlayback(); Clip c{buf, len, -1}; playQueue.push_back(c); }
}

static void fetchReset() {
  xSemaphoreTake(fetchLock, portMAX_DELAY);
  fetchGen++;
  fetchWantIdx = -1;
  if (fetchedBuf) free(fetchedBuf);
  fetchedBuf = nullptr;
  fetchedIdx = -1;
  xSemaphoreGive(fetchLock);
}

static void loadPlan() {
  planRows.clear();
  planDays.clear();
  planHws.clear();
  ovaMessage = "";
  JsonDocument hwDoc;
  api("GET", "/api/homework?openOnly=false", "", &hwDoc);
  JsonDocument doc;
  int code = api("GET", "/api/plan/upcoming?days=14", "", &doc);
  if (code != 200) { ovaMessage = "Kunde inte hämta planen (" + String(code) + ")."; decksLoaded = true; return; }
  for (JsonObject h : hwDoc.as<JsonArray>()) planHws.push_back(hwFromJson(h));
  for (JsonObject x : doc.as<JsonArray>()) {
    PlanRow r;
    r.id = x["id"] | 0L;
    r.date = x["planDate"] | "";
    r.task = clean(x["task"] | "");
    r.minutes = x["minutes"] | 0;
    r.done = !x["doneAt"].isNull();
    long hwId = x["homeworkId"] | 0L;
    r.hwId = hwId;
    r.type = x["type"] | "";
    parsePages(r.task, r.pageFrom, r.pageTo);
    for (JsonObject h : hwDoc.as<JsonArray>()) if ((h["id"] | 0L) == hwId) { r.subject = clean(h["subject"] | (h["title"] | "")); break; }
    planRows.push_back(r);
    if (std::find(planDays.begin(), planDays.end(), r.date) == planDays.end()) planDays.push_back(r.date);
  }
  std::sort(planDays.begin(), planDays.end());
  planDay = 0;
  if (planDays.empty()) ovaMessage = "Inget inplanerat de närmaste två veckorna.";
  decksLoaded = true;
}

static const char* WEEKDAYS_SV[] = {"Söndag", "Måndag", "Tisdag", "Onsdag", "Torsdag", "Fredag", "Lördag"};
static const char* WEEKDAYS_EN[] = {"Sunday", "Monday", "Tuesday", "Wednesday", "Thursday", "Friday", "Saturday"};
#define WEEKDAYS (ui::isEnglish() ? WEEKDAYS_EN : WEEKDAYS_SV)

static String dateLabel(const String& iso) {
  if (iso.length() < 10) return iso;
  struct tm t = {};
  t.tm_year = iso.substring(0, 4).toInt() - 1900;
  t.tm_mon = iso.substring(5, 7).toInt() - 1;
  t.tm_mday = iso.substring(8, 10).toInt();
  t.tm_hour = 12;
  time_t when = mktime(&t);
  struct tm now;
  if (getLocalTime(&now, 0)) {
    now.tm_hour = 12; now.tm_min = 0; now.tm_sec = 0;
    long days = lround(difftime(when, mktime(&now)) / 86400.0);
    if (days == 0) return ui::tr("Idag").c_str();
    if (days == 1) return ui::tr("Imorgon").c_str();
    if (days == -1) return ui::tr("Igår").c_str();
  }
  struct tm* lt = localtime(&when);
  return String(WEEKDAYS[lt->tm_wday]) + " " + String(t.tm_mday) + "/" + String(t.tm_mon + 1);
}


static void mixExerciseDone();
static void setLast(int kind, const String& result) {
  // Övningen startades från planen: bocka av momentet (poäng som vanligt)
  if (practicePlanItem && api("POST", "/api/plan/items/" + String(practicePlanItem) + "/done", "", nullptr) == 200) {
    for (auto& r : planRows) if (r.id == practicePlanItem) r.done = true;
    ui::toast("Bockat i planen");
  }
  practicePlanItem = 0;
  lastKind = kind;
  mixExerciseDone();
  String name;
  for (auto& m : makeList) if (m.id == lastHw) name = m.title;
  lastText = String(ui::tr(kind == 2 && oralDeck ? "Glosförhör" : MK_LABELS[kind]).c_str()) + (lastFocus.length() ? " · " + lastFocus : String()) +
             (name.length() ? " · " + name : String()) + (result.length() ? " · " + String(ui::tr(result.c_str()).c_str()) : String());
}

/** Dagar från idag till ett datum (YYYY-MM-DD); 0 = idag, negativt = passerat. Utan klocka: 999. */
static int daysUntil(const String& iso) {
  if (iso.length() < 10) return 999;
  struct tm t = {};
  t.tm_year = iso.substring(0, 4).toInt() - 1900;
  t.tm_mon = iso.substring(5, 7).toInt() - 1;
  t.tm_mday = iso.substring(8, 10).toInt();
  t.tm_hour = 12;
  struct tm now;
  if (!getLocalTime(&now, 0)) return 999;
  now.tm_hour = 12; now.tm_min = 0; now.tm_sec = 0;
  return (int)lround(difftime(mktime(&t), mktime(&now)) / 86400.0);
}

/** Ämnets färg – samma färger som i appen (färgen bestäms av ämnets namn). */
static uint32_t subjectColor(const String& subject, const String& title) {
  static const uint32_t COLORS[] = {0x2f6f5e, 0x2c63c9, 0xb7862a, 0xc8453b, 0x7a4fb5, 0x1f8a9e, 0xc2569b, 0x5c7d2e};
  String key = subject.length() ? subject : title;
  key.trim();
  key.toLowerCase();
  // samma hash som appen (h = h*31 + tecken), över Unicode-tecknen
  uint32_t h = 0;
  const uint8_t* p = (const uint8_t*)key.c_str();
  while (*p) {
    uint32_t cp; int n;
    if (*p < 0x80) { cp = *p; n = 1; }
    else if ((*p & 0xE0) == 0xC0) { cp = *p & 0x1F; n = 2; }
    else if ((*p & 0xF0) == 0xE0) { cp = *p & 0x0F; n = 3; }
    else { cp = *p & 0x07; n = 4; }
    for (int i = 1; i < n && p[i]; i++) cp = (cp << 6) | (p[i] & 0x3F);
    h = h * 31 + cp;
    p += n;
  }
  return COLORS[h % 8];
}

static void tickPractice() {
  // Övningstid: kort, Förklara/Testprov/Matcha par/Rätt ordning och uppläsning av läxor
  bool practicing = screen == Screen::OvaCard || screen == Screen::Game || (screen == Screen::HwDetail && listening);
  if (!practicing || !practiceId.length()) { lastActiveTick = millis(); return; }
  if (millis() - lastActiveTick >= 1000) {
    lastActiveTick += 1000;
    // Aktiv tid: nyss rört skärmen – eller lyssnar på uppläsningen (då rör man den inte)
    bool listeningNow = screen == Screen::HwDetail && listening;
    if (listeningNow || millis() - lastTouchAt < 120000) practiceActive++;
  }
}

// ---------------------------------------------------------------- vad som syns (modeller till ui.cpp)
static std::string S(const String& s) { return std::string(s.c_str()); }

static uint32_t bootStart = 0;
static int timerDrawn = -2;

static int timerLeftNow() {
  if (!sessionActive || !timerAt) return timerRemaining;
  int left = timerRemaining - (int)((millis() - timerAt) / 1000);
  return left < 0 ? 0 : left;
}

static void drawBoot() {
  bool wifi = WiFi.status() == WL_CONNECTED;
  String line = !wifi ? String("Ansluter till WiFi \"") + wifiSsidSaved() + "\" ..." : String("Hämtar läxor ...");
  String warn;
  if (millis() - bootStart > 30000) {
    warn = !wifi ? String("Hittar inget WiFi. Tryck Välj WiFi och välj nätverk (bara 2,4 GHz). (WiFi-status ") +
                       String((int)WiFi.status()) + ", " + String((unsigned)(heap_caps_get_free_size(MALLOC_CAP_INTERNAL) / 1024)) + " kB ledigt)"
                 : String("Får inget svar från Pluggis på ") + baseUrl() + ". Är servern igång?" +
                       (lastError.length() ? "\n" + lastError : String());
  }
  ui::showBoot(S(line), S(warn), !wifi && millis() - bootStart > 15000);
}

// ---------------------------------------------------------------- fokustimern
// Ett pass med nedräkning. Räknas som övningstid (poäng som vanligt) och bockar av planens moment när det är klart.
// Medan timern går stängs Tab5 inte av; utan tryck dämpas skärmen efter en minut.
struct FocusState {
  bool on = false, paused = false, done = false, onBreak = false, choose = false, warned = false;
  int total = 0;                 // sekunder
  uint32_t startedAt = 0, pausedAt = 0, pausedMs = 0;
  long planItem = 0, hwId = 0;
  String title, subject, reward, practice;
  uint32_t color = ui::ACCENT;
  int minutes = 0;
  // Övningspass från planen: timern går i toppraden medan övningarna byts av (ingen fokusskärm)
  bool mix = false;
  std::vector<String> kinds;     // quiz, match, cloze, order, explain/vocab – i den ordningen de görs
  int next = 0;
  uint32_t nextAt = 0;           // nästa övning startar (efter att resultatet visats en stund)
};
static FocusState fz;
/** Fokustimern räknar redan tiden (ett vanligt pass, inte ett övningspass). */
static bool focusCountsTime() { return fz.practice.length() > 0; }
static Screen focusReturn = Screen::Plan;
static bool focusDim = false;

static int focusLeft() {
  if (!fz.on) return 0;
  uint32_t now = fz.paused ? fz.pausedAt : millis();
  int gone = (int)((now - fz.startedAt - fz.pausedMs) / 1000);
  return std::max(0, fz.total - gone);
}
/** Det som visas i toppraden: -1 när ingen timer går. */
static int focusShownLeft() { return fz.on && !fz.done ? focusLeft() : -1; }
static int focusedSeconds() { return fz.onBreak ? 0 : std::max(0, fz.total - focusLeft()); }

static void focusPracticeEnd() {
  if (!fz.practice.length()) return;
  String id = fz.practice;
  fz.practice = "";
  JsonDocument r;
  api("POST", "/api/practice/" + id + "/end", "{\"activeSeconds\":" + String(focusedSeconds()) + "}", &r);
  // Lyssnar eleven fortfarande när timern är slut: då räknas lyssnandet vidare som vanligt
  if (listening && screen == Screen::HwDetail) practiceBegin();
}

static void focusBegin(int minutes, bool onBreak) {
  fz.on = true;
  fz.paused = fz.done = fz.warned = false;
  fz.onBreak = onBreak;
  fz.choose = false;
  fz.total = minutes * 60;
  fz.startedAt = millis();
  fz.pausedMs = 0;
  if (!onBreak && fz.mix) {
    fz.minutes = minutes;
  } else if (!onBreak) {
    fz.minutes = minutes;
    // Det som räknas just nu (lyssning, kort, spel) sparas först – sedan räknar fokustimern tiden
    if (practiceId.length()) practiceEnd();
    String what = "Fokus: " + (fz.title.length() ? fz.title : String("fritt pass"));
    what.replace("\"", "'");
    what.replace("\\", "/");
    JsonDocument doc;
    String body = "{\"what\":\"" + what + "\"" + (fz.hwId ? ",\"homeworkId\":" + String(fz.hwId) : "") + "}";
    fz.practice = api("POST", "/api/practice/start", body, &doc) == 200 ? String((const char*)(doc["id"] | "")) : "";
  }
  Serial.printf("[pluggis] fokus: %s %d min\n", fz.mix ? "övningspass" : onBreak ? "paus" : "pass", minutes);
  if (!fz.mix && screen != Screen::Focus) showScreen(Screen::Focus);
  dirtyAll = true;
}

static void focusStartFor(const String& title, const String& subject, uint32_t color, int minutes, long planItem, long hwId) {
  if (fz.on && !fz.done) focusPracticeEnd();
  if (screen != Screen::Focus) focusReturn = screen;
  fz = FocusState();
  fz.title = title;
  fz.subject = subject;
  fz.color = color;
  fz.planItem = planItem;
  fz.hwId = hwId;
  focusBegin(std::max(5, std::min(60, minutes)), false);
}

/** Passet är slut: belöning, övningstid och bocken i planen. */
static void focusFinished() {
  if (fz.onBreak) {
    fz.done = true;
    SFX_OK();
    dirtyAll = true;
    return;
  }
  if (fz.mix && (screen == Screen::OvaCard || screen == Screen::Game)) practiceEnd();   // övningstiden räknas
  focusPracticeEnd();
  fz.done = true;
  String reward = String(fz.minutes) + " min plugg";
  if (fz.planItem && api("POST", "/api/plan/items/" + String(fz.planItem) + "/done", "", nullptr) == 200) {
    reward += " · bockad i planen";
    for (auto& r : planRows) if (r.id == fz.planItem) r.done = true;
  }
  fz.reward = reward;
  SFX_DONE();
  M5.Display.setBrightness(cfg.bright);
  focusDim = false;
  if (screen != Screen::Focus) showScreen(Screen::Focus);
  dirtyAll = true;
}

/** Startar en övning av ett slag ("quiz", "match" …) för läxan – samma som när coachen ber om en. */
static void startKind(const String& kind, long hw) {
  pendingKind = kind;
  pendingHw = hw;
  pendingPractice = true;
}

/**
 * Ett övningsmoment i planen ("Gör ett snabbquiz", 15 min): timern startar med momentets minuter och övningarna
 * byts av – den som står i planen först, sedan matcha par, lucktext, rätt ordning, Förklara (glosförhör för
 * språk) – tills tiden är slut. Då bockas momentet av. Testprov görs som ett eget pass.
 */
static void mixStart(const PlanRow& r, const String& first) {
  if (fz.on && !fz.done) focusPracticeEnd();
  focusReturn = Screen::Plan;
  fz = FocusState();
  fz.mix = true;
  fz.title = r.task;
  fz.subject = r.subject;
  fz.color = subjectColor(r.subject, r.task);
  fz.planItem = r.id;
  fz.hwId = r.hwId;
  bool lang = isLanguageText(r.subject + " " + r.task);
  for (const char* k : {"quiz", "match", "cloze", "order", lang ? "vocab" : "explain"})
    if (first != k) fz.kinds.push_back(k);
  fz.kinds.insert(fz.kinds.begin(), first == "mix" ? String("quiz") : first);
  fz.next = 1;
  practicePlanItem = 0;   // bockas av när tiden är slut, inte efter första övningen
  focusBegin(std::max(5, std::min(60, r.minutes > 0 ? r.minutes : 15)), false);
  startKind(fz.kinds[0], fz.hwId);
}

/** En övning i passet är klar: nästa startar om en stund om det finns tid kvar. */
static void mixExerciseDone() {
  if (!fz.on || !fz.mix || fz.done) return;
  if (focusLeft() < 60) return;   // mindre än en minut kvar: passet tar slut av sig självt
  fz.nextAt = millis() + 5000;
  const String& k = fz.kinds[fz.next % fz.kinds.size()];
  static const char* names[][2] = {{"quiz", "Snabbquiz"}, {"match", "Matcha par"}, {"cloze", "Lucktext"}, {"order", "Rätt ordning"},
                                   {"explain", "Förklara"}, {"vocab", "Glosförhör"}};
  for (auto& n : names) if (k == n[0]) ui::toast(ui::tr("Nästa: ") + ui::tr(n[1]));
}

static void focusStop() {
  if (!fz.done) focusPracticeEnd();
  int min = focusedSeconds() / 60;
  bool early = fz.on && !fz.done && !fz.onBreak;
  fz = FocusState();
  if (focusDim) { focusDim = false; M5.Display.setBrightness(cfg.bright); }
  Screen back = focusReturn == Screen::Focus ? Screen::Plan : focusReturn;
  showScreen(back, back == Screen::Plan || back == Screen::OvaList || back == Screen::HwList);
  if (early && min > 0) ui::toast(std::to_string(min) + " min fokus");
}

/** Varje varv i loop(): sekunder, 5 minuter kvar, slut och dämpning. */
static void focusLoop() {
  if (!fz.on || fz.done) return;
  if (fz.mix && fz.nextAt && millis() > fz.nextAt) {
    fz.nextAt = 0;
    startKind(fz.kinds[fz.next++ % fz.kinds.size()], fz.hwId);
  }
  static int lastLeft = -1;
  int left = focusLeft();
  if (left != lastLeft) {
    lastLeft = left;
    ui::topTimer(left, fz.paused);
    if (screen == Screen::Focus) ui::focusTick(left, fz.total, fz.paused, fz.onBreak);
  }
  if (!fz.paused && !fz.onBreak && !fz.warned && fz.total > 10 * 60 && left <= 5 * 60) {
    fz.warned = true;
    playMelody(MEL_TICK, 1);
    ui::toast("5 minuter kvar");
  }
  if (left <= 0 && !fz.paused) { focusFinished(); return; }
  bool running = !fz.paused && !fz.mix;
  if (running && !focusDim && millis() - lastTouchAt > 60000) {
    focusDim = true;
    M5.Display.setBrightness(std::max(20, cfg.bright / 4));
  }
}

static void drawFocus() {
  ui::Focus m;
  m.choose = fz.choose || !fz.on;
  m.subject = S(fz.subject);
  m.title = S(fz.title);
  m.color = fz.color;
  m.total = fz.total;
  m.left = focusLeft();
  m.paused = fz.paused;
  m.done = fz.done;
  m.onBreak = fz.onBreak;
  m.reward = S(fz.reward);
  ui::buildFocus(m);
}

// ---------------------------------------------------------------- klockläget
// På laddaren, under pluggtid och när ingen rör Tab5: klockan, nästa prov och vad som är kvar idag, med låg ljusstyrka.
// På batteri gäller avstängningen som vanligt.
static bool clockOn = false;
static uint32_t clockFetchedAt = 0;
static ui::Clock clockData;
static constexpr int CLOCK_BRIGHT = 25;

static bool onUsb() {
  if (M5.Power.isCharging() == m5::Power_Class::is_charging) return true;
  int v = M5.Power.getVBUSVoltage();
  return v > 4300;
}
/** Är det tid för klockan (enligt inställningen)? */
static bool clockHours() {
  if (cfg.clockMode <= 0) return false;
  struct tm now;
  if (!getLocalTime(&now, 0)) return false;
  int from = cfg.clockMode == 2 ? 7 : 15, to = cfg.clockMode == 2 ? 22 : 21;
  return now.tm_hour >= from && now.tm_hour < to;
}

static const char* MONTHS_SV[] = {"januari", "februari", "mars", "april", "maj", "juni", "juli", "augusti", "september",
                                  "oktober", "november", "december"};
static const char* MONTHS_EN[] = {"January", "February", "March", "April", "May", "June", "July", "August", "September",
                                  "October", "November", "December"};
#define MONTHS (ui::isEnglish() ? MONTHS_EN : MONTHS_SV)

static void clockFetch() {
  clockFetchedAt = millis();
  clockData.next = clockData.nextWhen = "";
  clockData.nextSoon = false;
  clockData.items.clear();
  JsonDocument hw;
  if (api("GET", "/api/homework", "", &hw) == 200) {
    int best = 9999;
    for (JsonObject x : hw.as<JsonArray>()) {
      if (String(x["kind"] | "") != "TEST") continue;
      String due = x["dueDate"] | "";
      if (!due.length()) continue;
      int d = daysUntil(due);
      if (d < 0 || d >= best) continue;
      best = d;
      String subj = clean(x["subject"] | ""), title = clean(x["title"] | "");
      clockData.next = S(subj.length() && title.indexOf(subj) < 0 ? subj + ": " + title : title);
      clockData.nextWhen = d == 0 ? "idag" : d == 1 ? "imorgon" : "om " + std::to_string(d) + " dagar";
      clockData.nextSoon = d <= 1;
    }
  }
  JsonDocument plan;
  int total = 0, left = 0, count = 0, open = 0;
  if (api("GET", "/api/plan/upcoming?days=1", "", &plan) == 200) {
    for (JsonObject x : plan.as<JsonArray>()) {
      if (daysUntil(x["planDate"] | "") != 0) continue;
      int min = x["minutes"] | 0;
      bool done = !x["doneAt"].isNull();
      count++;
      total += min;
      if (!done) {
        open++;
        left += min;
        if (clockData.items.size() < 3) clockData.items.push_back(S(clean(x["task"] | "")));
      }
    }
  }
  clockData.today = !count ? std::string("Inget inplanerat idag")
                  : !open ? std::string("Allt klart idag!")
                          : std::to_string(open) + " av " + std::to_string(count) + " kvar · " + std::to_string(left) + " min";
}

static void clockDraw() {
  struct tm now;
  if (getLocalTime(&now, 0)) {
    char t[8];
    snprintf(t, sizeof(t), "%02d:%02d", now.tm_hour, now.tm_min);
    clockData.time = t;
    clockData.date = std::string(WEEKDAYS[now.tm_wday]) + " " + std::to_string(now.tm_mday) + " " + MONTHS[now.tm_mon];
  } else {
    clockData.time = "--:--";
    clockData.date = "";
  }
  ui::clockShow(&clockData);
  lv_refr_now(lvDisp);
}

static void clockEnter() {
  if (clockOn) return;
  Serial.println("[pluggis] klockläge (laddaren)");
  if (screen == Screen::HwDetail) listenStop(true);
  if (screen == Screen::OvaCard || screen == Screen::Game) practiceEnd();
  stopPlayback();
  sayStop();
  clockOn = true;
  asleep = false;
  idleWarned = false;
  ui::idleWarning(false);
  M5.Display.setBrightness(CLOCK_BRIGHT);
  clockFetch();
  clockDraw();
}

static void clockLeave() {
  if (!clockOn) return;
  clockOn = false;
  ui::clockShow(nullptr);
  M5.Display.setBrightness(cfg.bright);
  lastActivity = millis();
  dirtyAll = true;
}

/** I klockläget: ny minut, ny data var 15:e minut, och släck när pluggtiden är slut eller laddaren dras ur. */
static void clockLoop() {
  if (!clockOn) {
    // Släckt på laddaren (avstängningen gick inte): visa klockan när pluggtiden börjar
    static uint32_t lastCheck = 0;
    if (asleep && millis() - lastCheck > 30000) {
      lastCheck = millis();
      if (clockHours() && onUsb()) clockEnter();
    }
    return;
  }
  static int lastMin = -1;
  struct tm now;
  if (getLocalTime(&now, 0) && now.tm_min != lastMin) {
    lastMin = now.tm_min;
    if (millis() - clockFetchedAt > 15UL * 60000) clockFetch();
    int v = M5.Power.getVBUSVoltage();
    if (!clockHours() || (v > 0 && v < 4000)) {
      clockOn = false;
      ui::clockShow(nullptr);
      goToSleep();
      return;
    }
    clockDraw();
  }
}

static void drawTop() {
  ui::Top t;
  t.tab = (screen == Screen::Wifi || screen == Screen::Settings || screen == Screen::Entry || screen == Screen::Focus) ? -1 : screen == Screen::Coach ? 1 : (screen == Screen::HwList || screen == Screen::HwDetail) ? 2
        : screen == Screen::Plan ? 3 : 0;
  t.status = WiFi.status() != WL_CONNECTED ? "Inget WiFi" : !wsUp ? "Ansluter" : "";
  t.volume = volume;
  t.battery = batteryLevel;
  t.charging = batteryCharging;
  t.points = weekPoints >= 0 && pointsOn ? weekPoints : -1;
  t.focusLeft = focusShownLeft();
  t.focusPaused = fz.paused;
  ui::setTop(t);
}

/** "Pluggis gör ...\n\nDet kan ta en halv minut." → rubrik och liten text under. */
static void drawMessage(const String& msg, bool busy, const char* fallbackHint = "") {
  int br = msg.indexOf("\n\n");
  String text = br >= 0 ? msg.substring(0, br) : msg;
  String hint = br >= 0 ? msg.substring(br + 2) : String(fallbackHint);
  ui::buildMessage(S(text), busy, S(hint));
}

static void drawCoach() {
  ui::Coach m;
  m.cardMode = mode == Mode::Card;
  m.say = S(sayText);
  m.heard = S(heardText);
  m.thinking = thinking;
  m.front = S(cardFront);
  m.hint = S(cardHint);
  m.back = S(cardBack);
  m.answered = cardAnswered;
  m.correct = cardCorrect;
  m.box = cardBox;
  m.session = sessionActive;
  m.recording = recording;
  ui::buildCoach(m);
  timerDrawn = -2;
}

static void drawTimer() {
  int left = timerLeftNow();
  if (left == timerDrawn) return;
  timerDrawn = left;
  ui::coachTimer(sessionActive, left, timerTotal, S(sessionTask));
}

static void drawOvaList() {
  if (!decksLoaded) { ui::buildMessage("Hämtar läxor ...", true); return; }
  if (makeBusy.length()) { drawMessage(makeBusy, true); return; }
  if (ovaMessage.length()) { drawMessage(ovaMessage, false); return; }
  ui::Ova m;
  for (auto& x : makeList) {
    int days = x.due.length() ? daysUntil(x.due) : 999;
    ui::OvaRow r;
    r.title = S((x.test ? "Prov: " : "") + x.title);
    r.when = S(!x.due.length() ? String() : x.startNow ? String("börja nu") : days < 0 ? String("försenad") : dateLabel(x.due));
    r.whenTone = x.startNow ? ui::Tone::Good : days < 0 ? ui::Tone::Bad : days <= 2 ? ui::Tone::Warn : ui::Tone::Muted;
    r.color = subjectColor(x.subject, x.title);
    r.soon = days <= 7;
    m.rows.push_back(r);
  }
  auto& sel = makeList[makeIdx];
  m.selected = makeIdx;
  m.title = S((sel.test ? "Prov: " : "Läxa: ") + sel.title);
  m.meta = S((sel.subject.length() ? sel.subject : String("Ämne saknas")) + (sel.due.length() ? "  ·  " + dateLabel(sel.due) : String()));
  m.color = subjectColor(sel.subject, sel.title);
  m.topicsLoading = mkTopicsFor != sel.id;
  m.bookQs = m.topicsLoading ? 0 : mkBookQs;
  if (!m.topicsLoading) for (auto& t : mkTopics) m.topics.push_back(S(t));
  m.focus = mkFocus;
  m.count = mkCount;
  m.last = S(lastText);
  m.canAgain = lastKind >= 0;
  m.language = sel.language;
  ui::buildOva(m);
}

static void drawCard() {
  ui::Card m;
  m.deck = S(cur.name);
  m.answered = answered;
  m.round = ROUND;
  m.right = rightCount;
  m.done = noMoreCards;
  m.doneText = answered ? S("Bra jobbat! " + String(rightCount) + " av " + String(answered) + " rätt.") : "Inga kort att öva just nu.";
  m.question = S(qFront);
  m.hint = S(qHint);
  m.answer = S(qBack);
  for (auto& o : options) m.options.push_back(S(o));
  m.chosen = chosen;
  m.correct = correctIdx;
  m.revealed = revealed;
  m.languageDeck = isLanguageDeck() && !oralDeck;
  if (oralDeck) m.talk = "Håll in och säg det på svenska";
  m.spoken = S(spokenAnswer);
  m.verdict = voiceVerdict;
  m.recording = recording;
  ui::buildCard(m);
}

static uint32_t matchSecs = 0;   // tiden när alla par var klara (fryses)

static void drawGame() {
  if (gameMsg.length()) {
    bool busy = gameMsg.endsWith("...") || gameMsg.indexOf("...\n") >= 0;
    drawMessage(gameMsg, busy, busy ? "" : "Tryck för att gå tillbaka");
    return;
  }
  ui::Game m;
  m.title = S(gameTitle);
  m.recording = recording;
  m.done = gameDone;
  if (game == Game::Explain) {
    m.kind = 2;
    m.term = S(exConcept);
    m.heard = S(gameHeard);
    m.reply = S(exReply);
    for (auto& c : exCovered) m.covered.push_back(S(c));
    for (auto& c : exMissing) m.missing.push_back(S(c));
  } else if (game == Game::Exam) {
    m.kind = 3;
    if (!gameDone && examI < (int)examQs.size()) {
      auto& q = examQs[examI];
      m.qIndex = examI;
      m.qCount = examQs.size();
      m.question = S(q.question);
      for (auto& c : q.choices) m.choices.push_back(S(c));
      m.answer = S(examAns[examI]);
      m.lastQuestion = examI + 1 >= (int)examQs.size();
    }
    m.points = examPoints;
    m.maxPoints = examMax;
    m.percent = examPct;
    for (auto& r : examReview) m.review.push_back(S(r));
    for (auto& x : examMisses) m.misses.push_back({S(x.question), S(x.yours), S(x.right), x.open});
  } else if (game == Game::Match) {
    m.kind = 4;
    bool wrongNow = millis() < gWrongUntil;
    bool all = std::all_of(matched.begin(), matched.end(), [](bool b) { return b; });
    for (size_t i = 0; i < pairs.size(); i++) {
      int j = rightOrder[i];
      m.left.push_back(S(pairs[i].a));
      m.right.push_back(S(pairs[j].b));
      m.leftState.push_back(matched[i] ? ui::CellState::Matched : selL == (int)i ? ui::CellState::Selected
                            : wrongNow && gWrongA == (int)i ? ui::CellState::Wrong : ui::CellState::Normal);
      m.rightState.push_back(matched[j] ? ui::CellState::Matched : wrongNow && gWrongB == (int)i ? ui::CellState::Wrong
                             : ui::CellState::Normal);
    }
    if (all && !pairs.empty()) m.doneText = S("Klart på " + String(matchSecs) + " s!");
  } else {
    m.kind = 5;
    auto& sq = seqs[seqI];
    m.seqTitle = S(sq.title);
    m.prompt = S(sq.prompt);
    m.why = S(sq.why);
    m.seqIndex = seqI;
    m.seqCount = seqs.size();
    for (int k = 0; k < placed && k < (int)sq.steps.size(); k++) m.placed.push_back(S(sq.steps[k]));
    if (placed < (int)sq.steps.size())
      for (int s : shownSteps) m.steps.push_back(S(sq.steps[s]));
    m.wrongStep = millis() < gWrongUntil ? gWrongA : -1;
  }
  ui::buildGame(m);
}

static void drawHwList() {
  if (!decksLoaded) { ui::buildMessage("Hämtar läxor ...", true); return; }
  if (ovaMessage.length()) { drawMessage(ovaMessage, false); return; }
  std::vector<ui::HwTile> tiles;
  for (auto& h : hws) {
    bool test = h.kind == "TEST";
    tiles.push_back({S((test ? "Prov" : "Läxa") + (h.subject.length() ? String(" · ") + h.subject : String())), test, S(h.title),
                     S(h.due.length() ? dateLabel(h.due) : String()), subjectColor(h.subject, h.title)});
  }
  ui::buildHwList(tiles);
}

static void drawHwDetail() {
  ui::HwDetail m;
  bool test = hwCur.kind == "TEST";
  m.test = test;
  m.meta = S((test ? "Prov" : "Läxa") + (hwCur.subject.length() ? String(" · ") + hwCur.subject : String()) +
             (hwCur.due.length() ? String(" · ") + dateLabel(hwCur.due) : String()));
  m.title = S(hwCur.title);
  m.about = S(hwCur.about);
  m.hasMaterial = !sents.empty();
  if (m.hasMaterial) {
    int ch = chapterOf(listenDone ? -1 : listenPos);
    m.head = S(listenDone ? String("Allt uppläst!") : chapterLabel[ch] + "  ·  " + String(ch + 1) + " av " + String(chapterIds.size()));
    m.percent = listenDone ? 100 : 100 * listenPos / sents.size();
    m.line = S(listenDone ? String("Tryck Spela för att lyssna igen från början.")
               : ovaMessage.length() ? ovaMessage
               : listening || listenPos > 0 ? sents[std::min(listenPos, (int)sents.size() - 1)].text
               : String("Tryck Spela för att lyssna på allt material."));
  }
  if (qBusy) m.line = "Pluggis gör frågor om det du ska lyssna på ...";
  m.canSkip = listenSkip;
  if (qMode && qI < (int)qList.size()) {
    auto& q = qList[qI];
    m.qHead = S("Fråga " + String(qI + 1) + " av " + String(qList.size()) + " om det du hörde");
    m.question = S(q.question);
    for (size_t i = 0; i < q.choices.size(); i++) {
      m.choices.push_back(S(q.choices[i]));
      bool isRight = q.choices[i] == q.answer;
      m.choiceState.push_back(qPick < 0 ? 0 : isRight ? 1 : (int)i == qPick ? 2 : 4);
    }
  }
  m.listening = listening;
  m.playLabel = listening ? "Paus" : listenPos > 0 && !listenDone ? "Fortsätt" : "Spela";
  ui::buildHwDetail(m);
}

static void drawPlan() {
  if (!decksLoaded) { ui::buildMessage("Hämtar planen ...", true); return; }
  if (ovaMessage.length()) { drawMessage(ovaMessage, false); return; }
  String day = planDays[planDay];
  ui::Plan m;
  planShown.clear();
  for (size_t i = 0; i < planRows.size(); i++) {
    auto& r = planRows[i];
    if (r.date != day) continue;
    planShown.push_back(i);
    m.totalMinutes += r.minutes;
    if (r.done) m.doneMinutes += r.minutes;
    int action = !r.hwId ? 0 : isReadRow(r) ? 1 : planExercise(r).length() ? 2 : 0;
    m.items.push_back({S(r.subject), S(r.task), subjectColor(r.subject, r.task), r.minutes, r.done, action});
  }
  int left = m.totalMinutes - m.doneMinutes;
  m.day = S(dateLabel(day));
  m.summary = left ? S(String(left) + " min kvar av " + String(m.totalMinutes)) : std::string("Allt klart!");
  m.hasPrev = planDay > 0;
  m.hasNext = planDay + 1 < (int)planDays.size();
  ui::buildPlan(m);
}

// ---------------------------------------------------------------- WiFi-skärmen
static void drawWifi() {
  ui::Wifi m;
  m.scanning = wifiScanning;
  m.nets = wifiNets;
  m.busy = wifiTryAt != 0;
  m.ssid = S(wifiPick);
  m.manual = wifiManual;
  m.status = S(wifiMsg);
  m.statusTone = wifiMsgTone;
  ui::buildWifi(m);
}

static void wifiSay(const String& text, ui::Tone tone, bool busy) {
  wifiMsg = text;
  wifiMsgTone = tone;
  if (screen == Screen::Wifi) ui::wifiStatus(S(text), tone, busy);
}

static void wifiScan() {
  if (wifiScanning) return;
  wifiScanning = true;
  wifiSay("Söker ...", ui::Tone::Muted, true);
  // Medan WiFi försöker ansluta får man inte söka: stoppa försöket (det sparade nätet tas upp igen om 20 s)
  if (WiFi.status() != WL_CONNECTED) { WiFi.disconnect(); delay(50); }
  dirtyOva = true;
  int r = WiFi.scanNetworks(true);   // i bakgrunden; resultatet hämtas i pumpWifi()
  if (r == WIFI_SCAN_FAILED) {
    wifiScanning = false;
    wifiSay("Kunde inte söka efter nätverk", ui::Tone::Bad, false);
  }
}

static void openWifi() {
  wifiPick = "";
  wifiManual = false;
  wifiMsg = WiFi.status() == WL_CONNECTED ? "Ansluten till " + WiFi.SSID() : String("Inte ansluten");
  wifiMsgTone = WiFi.status() == WL_CONNECTED ? ui::Tone::Good : ui::Tone::Warn;
  showScreen(Screen::Wifi);
  dirtyAll = true;
  wifiScan();
}

/** Försök med ett nytt nätverk. Sparas först när det lyckats; annars tillbaka till det gamla. */
static void wifiConnect(const String& ssid, const String& pass) {
  Serial.printf("[pluggis] ansluter till WiFi \"%s\"\n", ssid.c_str());
  wifiTrySsid = ssid;
  wifiTryPass = pass;
  wifiTryAt = millis();
  wifiSay("Ansluter till " + ssid + " ...", ui::Tone::Muted, true);
  WiFi.disconnect();
  delay(100);
  WiFi.begin(ssid.c_str(), pass.c_str());
}

static void pumpWifi() {
  if (wifiScanning) {
    int n = WiFi.scanComplete();
    if (n == WIFI_SCAN_FAILED) {
      wifiScanning = false;
      wifiSay("Kunde inte söka efter nätverk", ui::Tone::Bad, false);
      dirtyOva = screen == Screen::Wifi && !wifiPick.length() && !wifiManual;
    } else if (n >= 0) {
      wifiNets.clear();
      String cur = WiFi.status() == WL_CONNECTED ? WiFi.SSID() : String();
      for (int i = 0; i < n; i++) {
        String ssid = WiFi.SSID(i);
        if (!ssid.length()) continue;   // dolda nätverk syns inte (använd "Dolt nätverk")
        auto dup = std::find_if(wifiNets.begin(), wifiNets.end(), [&](const ui::WifiNet& w) { return w.ssid == ssid.c_str(); });
        if (dup != wifiNets.end()) { dup->rssi = std::max(dup->rssi, (int)WiFi.RSSI(i)); continue; }
        wifiNets.push_back({S(ssid), (int)WiFi.RSSI(i), WiFi.encryptionType(i) != WIFI_AUTH_OPEN, ssid == cur});
      }
      std::sort(wifiNets.begin(), wifiNets.end(), [](const ui::WifiNet& a, const ui::WifiNet& b) {
        return a.current != b.current ? a.current : a.rssi > b.rssi;
      });
      WiFi.scanDelete();
      wifiScanning = false;
      Serial.printf("[pluggis] hittade %d WiFi-nätverk\n", (int)wifiNets.size());
      wifiSay(wifiNets.empty() ? String("Hittade inga nätverk") : String(wifiNets.size()) + " nätverk",
              wifiNets.empty() ? ui::Tone::Warn : ui::Tone::Muted, false);
      // bygg om listan bara om den syns (inte mitt i ett lösenord)
      if (screen == Screen::Wifi && !wifiPick.length() && !wifiManual) dirtyOva = true;
    }
  }
  if (!wifiTryAt) return;
  if (WiFi.status() == WL_CONNECTED && WiFi.SSID() == wifiTrySsid) {
    prefs.putString("wifiSsid", wifiTrySsid);
    prefs.putString("wifiPass", wifiTryPass);
    Serial.printf("[pluggis] ansluten till \"%s\" – sparat\n", wifiTrySsid.c_str());
    ui::toast("Ansluten till " + std::string(wifiTrySsid.c_str()));
    wifiTryAt = 0;
    wifiPick = "";
    wifiManual = false;
    dirtyTop = true;
    showScreen(Screen::OvaList, true);   // hämta läxorna på nya nätet
  } else if (millis() - wifiTryAt > 20000) {
    Serial.printf("[pluggis] kom inte in på \"%s\"\n", wifiTrySsid.c_str());
    wifiTryAt = 0;
    wifiSay("Kom inte in på " + wifiTrySsid + ". Fel lösenord?", ui::Tone::Bad, false);
    WiFi.disconnect();
    WiFi.begin(wifiSsidSaved().c_str(), wifiPassSaved().c_str());   // tillbaka till det sparade nätet
  }
}

// ---------------------------------------------------------------- inställningar
static void connectServer();
static void markActive();
enum class EntryField { Code, Server };
static EntryField entryField = EntryField::Code;

/** Den andra sparade servern (t.ex. hemma-IP och Funnel-adressen), så att det går att byta med ett tryck. */
struct OtherServer { String host; int port = 0; bool tls = false; };
static OtherServer otherServer() {
  OtherServer o;
  o.host = prefs.getString("host2", "");
  o.port = prefs.getInt("port2", 0);
  o.tls = prefs.getBool("tls2", false);
  if (!o.port) o.host = "";
  return o;
}

static void drawSettings() {
  ui::Settings m;
  bool wifi = WiFi.status() == WL_CONNECTED;
  m.wifi = wifi ? S(WiFi.SSID()) : "";
  m.rssi = wifi ? WiFi.RSSI() : -100;
  m.server = cfg.tls ? S(baseUrl()) : S(cfg.host + ":" + String(cfg.port));
  m.serverOk = wsUp;
  m.serverNote = wsUp ? "Ansluten" : S(lastError.length() ? lastError : String("Ansluter ..."));
  m.code = cfg.code ? S(cfg.auth) : "";
  m.student = S(studentName);
  m.idleMin = cfg.idleMin;
  m.brightness = cfg.bright;
  m.clockMode = cfg.clockMode;
  m.fwVersion = S(fwVersion());
  m.fwNote = S(fwNote.length() ? fwNote : String("Tryck Leta efter uppdatering för att se om det finns en ny version."));
  m.fwTone = fwTone;
  m.fwBusy = fwBusy;
  m.fwNew = S(fwNew);
  m.version = "Pluggis Tab5 · " __DATE__;
  ui::buildSettings(m);
}

static void drawEntry() {
  ui::Entry m;
  if (entryField == EntryField::Code) {
    m.title = "Elevens kod";
    m.code = true;
    m.value = cfg.code ? S(cfg.auth) : "";
    m.placeholder = "10 tecken";
    m.hint = "Samma kod som eleven loggar in med i Pluggis-appen (föräldravyn: Inställningar > Elever). "
             "Koden bestämmer vilken elev skärmen visar.";
  } else {
    m.title = "Serverns adress";
    OtherServer other = otherServer();
    if (other.host.length()) {   // två sparade: visa båda, tryck för att byta
      m.saved.push_back(S(baseUrl()));
      m.saved.push_back(S(baseUrl(other.host, other.port, other.tls)));
    }
    m.value = cfg.tls ? S(baseUrl()) : S(cfg.host + (cfg.port != 8080 ? ":" + String(cfg.port) : String()));
    m.placeholder = "192.168.1.20";
    m.hint = "IP-adressen till datorn där Pluggis körs (hostname -I på servern), t.ex. 192.168.1.20. "
             "Annan port än 8080: 192.168.1.20:9090. Via internet (Tailscale Funnel): https://datorn.tailnet.ts.net";
  }
  ui::buildEntry(m);
}

/** Provar en kod eller adress mot servern innan den sparas (GET /api/chat/me). */
static bool tryServer(const String& host, int port, bool tls, const String& auth, String& name) {
  NetClient net;
  HTTPClient http;
  String url = baseUrl(host, port, tls) + "/api/chat/me";
  if (!http.begin(net.get(tls), url)) return false;
  http.setTimeout(6000);
  http.addHeader("X-Pluggis-Token", auth.c_str());
  int code = http.GET();
  if (code == 200) {
    JsonDocument d;
    if (!deserializeJson(d, http.getString())) name = d["name"] | "";
  }
  http.end();
  Serial.printf("[pluggis] provar %s med %s: %d\n", url.c_str(), (auth.length() == 5 || auth.length() == 10) ? "elevkod" : "token", code);
  lastError = code == 200 ? String() : code <= 0 ? "ingen kontakt med " + host + ":" + String(port) : "servern svarade " + String(code);
  return code == 200;
}

/** Ny elev eller server: spara, koppla om och hämta allt på nytt. */
static void applyServer() {
  meLoaded = false;
  studentName = "";
  connectServer();
  dirtyTop = true;
}

/** Byter till en server (redan provad): den förra sparas som den andra. */
static void useServer(const String& host, int port, bool tls) {
  if (host != cfg.host || port != cfg.port || tls != cfg.tls) {
    prefs.putString("host2", cfg.host);
    prefs.putInt("port2", cfg.port);
    prefs.putBool("tls2", cfg.tls);
  }
  prefs.putString("host", host);
  prefs.putInt("port", port);
  prefs.putBool("tls", tls);
  cfg.host = host;
  cfg.port = port;
  cfg.tls = tls;
  applyServer();
}

/** Tryck på en sparad server i listan: 0 = den som används, 1 = den andra. */
static void entrySaved(int i) {
  if (i == 0) { showScreen(Screen::Settings); return; }
  OtherServer o = otherServer();
  if (!o.host.length()) return;
  ui::entryStatus("Provar " + std::string(o.host.c_str()) + " ...", ui::Tone::Muted, true);
  lv_refr_now(lvDisp);
  String name;
  if (!tryServer(o.host, o.port, o.tls, cfg.auth, name)) {
    ui::entryStatus(S("Får ingen kontakt: " + lastError), ui::Tone::Bad, false);
    return;
  }
  useServer(o.host, o.port, o.tls);
  ui::toast("Bytte till " + std::string(baseUrl().c_str()));
  showScreen(Screen::OvaList, true);
}

static void entryOk() {
  String v = String(ui::entryText().c_str());
  v.trim();
  if (entryField == EntryField::Code) {
    v.toUpperCase();
    v.replace(" ", "");
    v.replace("-", "");
    if (v.length() != 10 && v.length() != 5) { ui::entryStatus("Koden är 10 tecken", ui::Tone::Warn, false); return; }
    ui::entryStatus("Provar koden ...", ui::Tone::Muted, true);
    lv_refr_now(lvDisp);
    String name;
    if (!tryServer(cfg.host, cfg.port, cfg.tls, v, name)) {
      ui::entryStatus(lastError.startsWith("servern svarade 401") || lastError.startsWith("servern svarade 403")
                          ? "Koden finns inte – kolla den i föräldravyn" : S("Kunde inte prova koden: " + lastError),
                      ui::Tone::Bad, false);
      return;
    }
    prefs.putString("code", v);
    cfg.auth = v;
    cfg.device = "elevkod";
    cfg.code = true;
    applyServer();
    ui::toast("Nu är det " + std::string(name.length() ? name.c_str() : "eleven") + "s Pluggis");
  } else {
    String host = v;
    host.trim();
    // https://… (t.ex. Tailscale Funnel) → krypterat, port 443. En *.ts.net-adress utan http:// blir också https.
    bool tls = host.startsWith("https://") || (!host.startsWith("http://") && host.endsWith(".ts.net"));
    host.replace("https://", "");
    host.replace("http://", "");
    int slash = host.indexOf('/');
    if (slash >= 0) host = host.substring(0, slash);
    int port = tls ? 443 : 8080;
    int colon = host.indexOf(':');
    if (colon > 0) { port = host.substring(colon + 1).toInt(); host = host.substring(0, colon); }
    if (!host.length() || port <= 0 || port > 65535) { ui::entryStatus("Skriv t.ex. 192.168.1.20", ui::Tone::Warn, false); return; }
    ui::entryStatus("Provar " + std::string(host.c_str()) + " ...", ui::Tone::Muted, true);
    lv_refr_now(lvDisp);
    String name;
    if (!tryServer(host, port, tls, cfg.auth, name)) {
      ui::entryStatus(S("Får ingen kontakt: " + lastError), ui::Tone::Bad, false);
      return;
    }
    useServer(host, port, tls);
    ui::toast("Servern sparad");
  }
  showScreen(Screen::OvaList, true);   // hämta läxorna med den nya inställningen
}

static void drawScreen() {
  switch (screen) {
    case Screen::Coach: drawCoach(); break;
    case Screen::OvaList: drawOvaList(); break;
    case Screen::OvaCard: drawCard(); break;
    case Screen::Game: drawGame(); break;
    case Screen::HwList: drawHwList(); break;
    case Screen::HwDetail: drawHwDetail(); break;
    case Screen::Plan: drawPlan(); break;
    case Screen::Wifi: drawWifi(); break;
    case Screen::Settings: drawSettings(); break;
    case Screen::Entry: drawEntry(); break;
    case Screen::Focus: drawFocus(); break;
  }
}

/** Bygger om det som ändrats och ritar direkt (så att "Hämtar …" syns innan ett långt anrop). */
static void redraw() {
  if (booting) { drawBoot(); lv_refr_now(lvDisp); return; }
  if (dirtyAll) {
    dirtyTop = true;
    if (screen == Screen::Coach) dirtyMain = true; else dirtyOva = true;
    dirtyAll = false;
  }
  bool any = dirtyTop || dirtyMain || dirtyTimer || dirtyOva;
  if (dirtyTop) { drawTop(); dirtyTop = false; }
  if (screen == Screen::Coach) {
    if (dirtyMain) { drawCoach(); dirtyMain = false; dirtyTimer = true; }
    if (dirtyTimer) { drawTimer(); dirtyTimer = false; }
  } else {
    dirtyMain = dirtyTimer = false;
    if (dirtyOva) { drawScreen(); dirtyOva = false; }
  }
  if (any) lv_refr_now(lvDisp);
}

/** Läser inställningarna: sparade i Tab5 först, annars config.h. */
/**
 * Värden som bara finns i config.h sparas i Tab5 första gången, så att en firmware som byggts utan config.h
 * (CI, uppdatering över WiFi) har samma WiFi, server och elevkod. Exempelvärdena sparas inte.
 */
static void keepConfigH() {
  if (!prefs.getString("host", "").length() && String(PLUGGIS_HOST) != "192.168.1.20") {
    prefs.putString("host", PLUGGIS_HOST);
    prefs.putInt("port", PLUGGIS_PORT);
    prefs.putBool("tls", PLUGGIS_TLS);
  }
#if defined(PLUGGIS_CODE)
  if (!prefs.getString("code", "").length() && String(PLUGGIS_CODE) != "ABCDE") prefs.putString("code", PLUGGIS_CODE);
#endif
  if (!prefs.getString("wifiSsid", "").length() && String(PLUGGIS_WIFI_SSID) != "ditt-wifi" && strlen(PLUGGIS_WIFI_SSID)) {
    prefs.putString("wifiSsid", PLUGGIS_WIFI_SSID);
    prefs.putString("wifiPass", PLUGGIS_WIFI_PASS);
  }
}

static void loadCfg() {
  keepConfigH();
  cfg.host = prefs.getString("host", PLUGGIS_HOST);
  cfg.port = prefs.getInt("port", PLUGGIS_PORT);
  cfg.tls = prefs.getBool("tls", PLUGGIS_TLS);
  String code = prefs.getString("code", "");
#if defined(PLUGGIS_CODE)
  if (!code.length()) code = PLUGGIS_CODE;
#endif
  if (code.length()) {
    cfg.auth = code;
    cfg.device = "elevkod";   // servern byter till elevens eget enhets-id
    cfg.code = true;
  } else {
#if defined(PLUGGIS_TOKEN)
    cfg.auth = PLUGGIS_TOKEN;   // äldre config.h: fungerar om PLUGGIS_TOKEN är elevens kod
    cfg.device = "elevkod";
    cfg.code = true;
#endif
  }
  cfg.idleMin = prefs.getInt("idleMin", PLUGGIS_IDLE_MINUTES);
  cfg.bright = prefs.getInt("bright", 200);
  cfg.clockMode = prefs.getInt("clockMode", 1);
  studyMin = prefs.getInt("studyMin", -1);
  studyDaysMask = prefs.getInt("studyDays", 0x7F);
  ui::setEnglish(prefs.getString("lang", "sv") == "en");
}

/** (Om)startar WebSocket mot servern med nuvarande adress och kod. */
static void connectServer() {
  ws.disconnect();
  wsUp = false;
  String url = String("/ws/device?deviceId=") + cfg.device + "&token=" + cfg.auth;
  if (cfg.tls) ws.beginSslWithCA(cfg.host.c_str(), cfg.port, url.c_str(), PLUGGIS_ROOT_CA);
  else ws.begin(cfg.host.c_str(), cfg.port, url.c_str());
}

static void setVolume(int v) {
  volume = v < 0 ? 0 : v > 255 ? 255 : v;
  M5.Speaker.setVolume(volume);
  prefs.putInt("volume", volume);
  if (!M5.Speaker.isPlaying()) playMelody(MEL_TICK, 1);
  dirtyTop = true;
}

// ---------------------------------------------------------------- vad eleven tryckte på (från ui.cpp)
static void startExercise(int i, long hw) {
  if (i == 0) makeQuiz(hw, "quiz");
  else if (i == 1) makeQuiz(hw, "cloze");
  else if (i == 2 && makeIdx < (int)makeList.size() && makeList[makeIdx].language) makeQuiz(hw, "vocab");
  else startGame(i, hw, makeList[makeIdx].label);
}

static void examNext() {
  if (++examI >= (int)examQs.size()) { examI = examQs.size() - 1; examSubmit(); }
  dirtyOva = true;
}

static void orderNextSeq() {
  if (++seqI >= (int)seqs.size()) { gameDoneReport("order"); setLast(5, "klart"); gameExit(); return; }
  placed = 0;
  shownSteps.clear();
  for (size_t i = 0; i < seqs[seqI].steps.size(); i++) shownSteps.push_back(i);
  for (int i = shownSteps.size() - 1; i > 0; i--) std::swap(shownSteps[i], shownSteps[esp_random() % (i + 1)]);
  sayAloud(seqs[seqI].title + ". " + seqs[seqI].prompt);
  dirtyOva = true;
}

/** Tryck på en tom yta: gå tillbaka, nästa, eller försök igen – beroende på skärmen. */
static void onBackground() {
  switch (screen) {
    case Screen::Coach:
      if (mode == Mode::Card && cardAnswered) { mode = Mode::Coach; dirtyMain = true; }
      break;
    case Screen::OvaList:
      if (ovaMessage.length()) { decksLoaded = false; dirtyOva = true; redraw(); loadDecks(); dirtyOva = true; }
      break;
    case Screen::OvaCard:
      if (noMoreCards) showScreen(Screen::OvaList, true);
      else if (options.size() >= 2 && chosen >= 0) { nextCard(); dirtyOva = true; }
      break;
    case Screen::Game:
      if (gameMsg.length()) { if (!gameMsg.endsWith("...")) gameExit(); break; }
      if (game == Game::Order && placed >= (int)seqs[seqI].steps.size()) { orderNextSeq(); break; }
      if (gameDone || (game == Game::Match && std::all_of(matched.begin(), matched.end(), [](bool b) { return b; }))) gameExit();
      break;
    default:
      if (ovaMessage.length()) showScreen(screen, true);   // försök hämta igen
      break;
  }
}

// ---------------------------------------------------------------- uppdatering över WiFi
// Servern hämtar firmware.bin från GitHub-releasen "tab5" (byggd av CI) när man letar efter en uppdatering.
// Tab5 laddar ner den från servern till den lediga app-partitionen och startar om. Efter omstarten måste den nya
// versionen nå servern inom två minuter (med WiFi uppe), annars startar Tab5 om på den gamla.

static void firmwareCheck() {
  if (fwBusy) return;
  fwBusy = true;
  fwNote = "Letar efter uppdatering ...";
  fwTone = ui::Tone::Muted;
  dirtyOva = true;
  redraw();
  JsonDocument doc;
  int code = api("POST", "/api/firmware/check", "", &doc, 180000);   // servern kan behöva hämta från GitHub
  fwBusy = false;
  fwNew = "";
  if (code != 200) {
    fwNote = "Kunde inte fråga servern (" + String(code) + ")";
    fwTone = ui::Tone::Bad;
  } else if (!(doc["available"] | false)) {
    String err = doc["lastError"] | "";
    fwNote = err.length() ? "Ingen firmware på servern: " + err : String("Ingen firmware på servern än.");
    fwTone = ui::Tone::Warn;
  } else {
    String v = doc["version"] | "";
    if (v == fwVersion()) {
      fwNote = "Du har den senaste versionen.";
      fwTone = ui::Tone::Good;
    } else {
      fwNew = v;
      fwNote = "Ny version finns: " + v + " (" + String((long)(doc["size"] | 0L) / 1024) + " kB)";
      fwTone = ui::Tone::Warn;
    }
  }
  dirtyOva = true;
}

static void firmwareUpdate() {
  if (fwBusy || !fwNew.length()) return;
  if (fz.on && !fz.done) { fwNote = "Avsluta fokustimern först."; fwTone = ui::Tone::Warn; dirtyOva = true; return; }
  if (batteryLevel >= 0 && batteryLevel < 30 && !batteryCharging) {
    fwNote = "För lite batteri – sätt Tab5 i laddaren först.";
    fwTone = ui::Tone::Warn;
    dirtyOva = true;
    return;
  }
  fwBusy = true;
  stopPlayback();
  sayStop();
  practiceEnd();
  dirtyOva = true;
  redraw();
  auto fail = [](const String& why) {
    Serial.printf("[pluggis] uppdatering misslyckades: %s\n", why.c_str());
    Update.abort();
    fwBusy = false;
    fwNote = "Uppdateringen misslyckades: " + why;
    fwTone = ui::Tone::Bad;
    dirtyOva = true;
  };
  NetClient net;
  HTTPClient http;
  String url = baseUrl() + "/api/firmware/download?deviceId=" + cfg.device.c_str();
  if (!http.begin(net.get(cfg.tls), url)) { fail("ingen kontakt med servern"); return; }
  http.setTimeout(30000);
  http.addHeader("X-Pluggis-Token", cfg.auth.c_str());
  const char* keep[] = {"X-Firmware-Version", "X-Firmware-MD5"};
  http.collectHeaders(keep, 2);
  int code = http.GET();
  if (code != 200) { http.end(); fail("servern svarade " + String(code)); return; }
  int size = http.getSize();
  String version = http.header("X-Firmware-Version"), md5 = http.header("X-Firmware-MD5");
  if (size <= 0) { http.end(); fail("okänd storlek"); return; }
  if (!Update.begin(size)) { http.end(); fail(Update.errorString()); return; }
  if (md5.length() == 32) Update.setMD5(md5.c_str());
  WiFiClient* in = http.getStreamPtr();
  const size_t BUF = 16384;
  uint8_t* buf = (uint8_t*)heap_caps_malloc(BUF, MALLOC_CAP_SPIRAM | MALLOC_CAP_8BIT);
  if (!buf) { http.end(); fail("för lite minne"); return; }
  int done = 0, shown = -1;
  uint32_t lastData = millis();
  ui::firmwareProgress(0, "Laddar ner ... 0 %");
  lv_refr_now(lvDisp);
  while (done < size) {
    size_t n = in->available();
    if (n) {
      n = in->readBytes(buf, std::min(n, BUF));
      if (Update.write(buf, n) != n) { free(buf); http.end(); fail(Update.errorString()); return; }
      done += n;
      lastData = millis();
      int pct = (int)(100LL * done / size);
      if (pct != shown) {
        shown = pct;
        ui::firmwareProgress(pct, "Laddar ner ... " + std::to_string(pct) + " %");
        lv_refr_now(lvDisp);
      }
    } else {
      if (!in->connected() || millis() - lastData > 20000) { free(buf); http.end(); fail("nedladdningen avbröts"); return; }
      delay(2);
    }
  }
  free(buf);
  http.end();
  if (!Update.end(true)) { fail(Update.errorString()); return; }   // kontrollerar MD5 och byter app-partition
  prefs.putString("fwPending", version.length() ? version : fwNew);
  prefs.putString("fwPrev", fwVersion());
  Serial.printf("[pluggis] firmware %s installerad – startar om\n", fwNew.c_str());
  ui::buildMessage("Uppdaterad till " + std::string(fwNew.c_str()) + ". Startar om ...", true);
  lv_refr_now(lvDisp);
  delay(800);
  quietRestart();
}

/**
 * Efter en uppdatering: när den nya versionen når servern är den godkänd. Har WiFi varit uppe i två minuter utan
 * att servern svarat startar Tab5 om på den gamla versionen.
 */
static void firmwareConfirm() {
  static bool checked = false;
  if (checked) return;
  String pending = prefs.getString("fwPending", "");
  String rolledBack = prefs.getString("fwRolledBack", "");
  if (rolledBack.length() && wsUp) {
    prefs.remove("fwRolledBack");
    ui::info("Uppdateringen fungerade inte", "Version " + std::string(rolledBack.c_str()) + " kom inte i kontakt med Pluggis, så Tab5 gick tillbaka till " +
             std::string(fwVersion().c_str()) + ".", "", ui::Act::None);
  }
  if (!pending.length() || pending != fwVersion()) {
    if (pending.length()) prefs.remove("fwPending");
    if (!rolledBack.length() || wsUp) checked = true;
    return;
  }
  if (wsUp && meLoaded) {
    esp_ota_mark_app_valid_cancel_rollback();
    prefs.remove("fwPending");
    checked = true;
    ui::toast("Uppdaterad till " + std::string(fwVersion().c_str()));
    Serial.println("[pluggis] ny firmware godkänd");
    return;
  }
  static uint32_t wifiSince = 0;
  if (WiFi.status() != WL_CONNECTED) { wifiSince = 0; return; }
  if (!wifiSince) wifiSince = millis();
  if (millis() - wifiSince > 120000) {
    const esp_partition_t* old = esp_ota_get_next_update_partition(nullptr);   // den andra app-partitionen = förra versionen
    Serial.println("[pluggis] ny firmware når inte servern – tillbaka till förra versionen");
    prefs.remove("fwPending");
    prefs.putString("fwRolledBack", fwVersion());
    if (old && esp_ota_set_boot_partition(old) == 0) {
      ui::buildMessage("Uppdateringen fungerade inte. Startar om på förra versionen ...", true);
      lv_refr_now(lvDisp);
      delay(1500);
      quietRestart();
    }
    checked = true;
  }
}

static void onAction(const ui::Action& a) {
  lastTouchAt = millis();
  switch (a.act) {
    case ui::Act::Tab: {
      static const Screen tabs[4] = {Screen::OvaList, Screen::Coach, Screen::HwList, Screen::Plan};
      showScreen(tabs[a.a & 3]);
      break;
    }
    case ui::Act::VolDown: setVolume(volume - 32); break;
    case ui::Act::VolUp: setVolume(volume + 32); break;
    case ui::Act::Background: onBackground(); break;
    case ui::Act::WifiOpen: openWifi(); break;
    case ui::Act::SetOpen: showScreen(Screen::Settings); break;
    case ui::Act::SetBack: showScreen(Screen::OvaList); break;
    case ui::Act::SetWifi: openWifi(); break;
    case ui::Act::SetServer: entryField = EntryField::Server; showScreen(Screen::Entry); break;
    case ui::Act::SetCode: entryField = EntryField::Code; showScreen(Screen::Entry); break;
    case ui::Act::EntryOk: entryOk(); break;
    case ui::Act::EntrySaved: entrySaved(a.a); break;
    case ui::Act::EntryBack: showScreen(Screen::Settings); break;
    case ui::Act::SetFwCheck: firmwareCheck(); break;
    case ui::Act::SetFwUpdate: firmwareUpdate(); break;
    case ui::Act::SetClock:
      cfg.clockMode = std::max(0, std::min(2, a.a));
      prefs.putInt("clockMode", cfg.clockMode);
      dirtyOva = true;
      break;
    case ui::Act::FocusTop:
      if (fz.on && !fz.done) {
        // Något är igång: fråga direkt om det ska avslutas
        int left = std::max(0, (focusLeft() + 59) / 60);
        String what = fz.onBreak ? String("Pausen") : fz.title.length() ? fz.title : String("Pluggpasset");
        ui::confirm(fz.onBreak ? "Avsluta pausen?" : "Avsluta passet?",
                    S(what) + "\n" + std::to_string(left) + " min kvar", "Avsluta", ui::Act::FocusEnd, "Fortsätt");
      } else if (fz.on) { if (screen != Screen::Focus) showScreen(Screen::Focus); }
      else {
        if (screen != Screen::Focus) focusReturn = screen;
        fz = FocusState();
        fz.choose = true;
        showScreen(Screen::Focus, true);
      }
      break;
    case ui::Act::FocusStart: focusStartFor("", "", ui::ACCENT, a.a, 0, 0); break;
    case ui::Act::FocusPause:
      if (!fz.on || fz.done) break;
      if (fz.paused) { fz.pausedMs += millis() - fz.pausedAt; fz.paused = false; }
      else { fz.pausedAt = millis(); fz.paused = true; }
      dirtyAll = true;
      break;
    case ui::Act::FocusEnd: focusStop(); break;
    case ui::Act::FocusBreak: focusBegin(5, true); break;
    case ui::Act::FocusAgain: {
      // ett pass till med samma sak (planens moment är redan bockat)
      FocusState keep = fz;
      fz = FocusState();
      fz.title = keep.title; fz.subject = keep.subject; fz.color = keep.color; fz.hwId = keep.hwId;
      focusBegin(keep.minutes > 0 ? keep.minutes : 25, false);
      break;
    }
    case ui::Act::FocusDone: focusStop(); break;
    case ui::Act::PlanTimer: {
      if (a.a >= (int)planShown.size()) break;
      auto& r = planRows[planShown[a.a]];
      if (r.done) break;
      focusStartFor(r.task, r.subject, subjectColor(r.subject, r.task), r.minutes > 0 ? r.minutes : 25, r.id, r.hwId);
      break;
    }
    case ui::Act::SetIdle:
      cfg.idleMin = a.a;
      prefs.putInt("idleMin", cfg.idleMin);
      markActive();
      dirtyOva = true;
      break;
    case ui::Act::SetBright:
      cfg.bright = std::max(30, std::min(255, a.a));
      M5.Display.setBrightness(cfg.bright);
      break;
    case ui::Act::SetBrightDone:
      cfg.bright = std::max(30, std::min(255, a.a));
      M5.Display.setBrightness(cfg.bright);
      prefs.putInt("bright", cfg.bright);
      break;
    case ui::Act::SetPowerOff:
      powerOffNow();
      break;
    case ui::Act::SetRestart:
      ui::buildMessage("Startar om ...", true);
      lv_refr_now(lvDisp);
      delay(300);
      quietRestart();
      break;
    case ui::Act::WifiScan: wifiScan(); break;
    case ui::Act::WifiPick:
      if (a.a >= (int)wifiNets.size()) break;
      if (!wifiNets[a.a].secure) { wifiConnect(String(wifiNets[a.a].ssid.c_str()), ""); break; }
      wifiPick = wifiNets[a.a].ssid.c_str();
      wifiManual = false;
      wifiMsg = "";
      dirtyOva = true;
      break;
    case ui::Act::WifiManual: wifiManual = true; wifiPick = ""; wifiMsg = ""; dirtyOva = true; break;
    case ui::Act::WifiConnect: {
      String ssid = wifiManual ? String(ui::wifiSsidInput().c_str()) : wifiPick;
      ssid.trim();
      if (!ssid.length()) { ui::wifiStatus("Skriv nätverkets namn", ui::Tone::Warn, false); break; }
      wifiConnect(ssid, String(ui::wifiPassword().c_str()));
      break;
    }
    case ui::Act::WifiBack:
      if (wifiPick.length() || wifiManual) { wifiPick = ""; wifiManual = false; wifiMsg = ""; dirtyOva = true; }
      else showScreen(Screen::OvaList, true);
      break;
    case ui::Act::Status:
    case ui::Act::SetDetails: {   // anslutningsdetaljer (även "Detaljer" i inställningarna)
      bool wifi = WiFi.status() == WL_CONNECTED;
      String t = wifi ? "WiFi: ansluten till \"" + WiFi.SSID() + "\" (" + WiFi.localIP().toString() + ", signal " +
                            String(WiFi.RSSI()) + " dBm)"
                      : "WiFi: inte ansluten (status " + String((int)WiFi.status()) + ") till \"" + wifiSsidSaved() + "\"";
      t += "\nServer: " + baseUrl() +
           (cfg.code ? " med elevkod " + cfg.auth : " som \"" + cfg.device + "\"") +
           (studentName.length() ? " (" + studentName + ")" : String());
      t += "\nChatten (WebSocket): " + String(wsUp ? "uppe" : "nere") + " – " + wsLast +
           (wsLastAt ? " för " + String((millis() - wsLastAt) / 1000) + " s sedan" : String()) + ", " + String(wsTries) + " försök";
      t += "\nLäxor hämtade: " + String(decksLoaded ? "ja" : "nej");
      if (lastError.length()) t += "\nSenaste fel: " + lastError;
      t += "\nLedigt minne: " + String((unsigned)(heap_caps_get_free_size(MALLOC_CAP_INTERNAL) / 1024)) + " kB internt, " +
           String((unsigned)(heap_caps_get_free_size(MALLOC_CAP_SPIRAM) / 1024)) + " kB PSRAM";
      Serial.printf("[pluggis] status:\n%s\n", t.c_str());
      t += "\nVersion: " __DATE__ " " __TIME__;
      ui::info("Anslutning", S(t), "Byt WiFi", ui::Act::WifiOpen);
      break;
    }
    case ui::Act::TalkPress: startRecording(); break;

    // --- Öva
    case ui::Act::OvaSelect:
      if (a.a >= 0 && a.a < (int)makeList.size() && !makeBusy.length()) { makeIdx = a.a; mkFocus = 0; dirtyOva = true; }
      break;
    case ui::Act::OvaFocus: mkFocus = a.a; dirtyOva = true; break;
    case ui::Act::OvaCount: mkCount = mkCount == 0 ? 10 : mkCount >= 20 ? 0 : mkCount + 5; dirtyOva = true; break;
    case ui::Act::OvaExercise:
      if (!makeList.empty() && !makeBusy.length()) startExercise(a.a, makeList[makeIdx].id);
      break;
    case ui::Act::OvaBook:
      if (makeList.empty() || makeBusy.length() || mkBookQs <= 0) break;
      examBook = true;
      startGame(3, makeList[makeIdx].id, makeList[makeIdx].label);
      break;
    case ui::Act::OvaAgain:
      if (lastKind < 0) break;
      for (size_t i = 0; i < makeList.size(); i++) if (makeList[i].id == lastHw) makeIdx = i;
      mkFocus = 0;
      for (size_t i = 0; i < mkTopics.size(); i++) if (mkTopicsFor == lastHw && mkTopics[i] == lastFocus) mkFocus = i + 1;
      startExercise(lastKind, lastHw);
      break;

    // --- ett kort
    case ui::Act::CardSpeak:
      if (noMoreCards) break;
      if (options.size() >= 2 && chosen >= 0) { nextCard(); dirtyOva = true; break; }
      if (revealed && *deckLang()) sayCardSide(looksSwedish(qFront) ? qBack : qFront);
      else sayCardSide(revealed ? qFront + ". " + qBack : qFront);
      break;
    case ui::Act::CardOption: {
      if (chosen >= 0 || a.a >= (int)options.size()) break;
      chosen = a.a;
      bool ok = a.a == correctIdx;
      if (ok) SFX_OK(); else SFX_BAD();
      dirtyOva = true;
      redraw();
      if (*deckLang()) { delay(450); sayCardSide(looksSwedish(qFront) ? qBack : qFront); }
      grade(ok);
      dirtyOva = true;
      break;
    }
    case ui::Act::CardNext: nextCard(); dirtyOva = true; break;
    case ui::Act::CardReveal:
      revealed = true;
      dirtyOva = true;
      if (isLanguageDeck()) sayCardSide(looksSwedish(qFront) ? qBack : qFront);
      break;
    case ui::Act::CardKnew:
    case ui::Act::CardDidnt:
      grade(a.act == ui::Act::CardKnew);
      nextCard();
      dirtyOva = true;
      break;

    // --- Förklara, Testprov, Matcha par, Rätt ordning
    case ui::Act::GameSpeak:
      if (game == Game::Exam) { examSpoken = -1; examSpeak(); }
      else if (game == Game::Explain) sayAloud(exReply);
      break;
    case ui::Act::GameChoice: {
      if (game != Game::Exam || gameDone || examI >= (int)examQs.size()) break;
      auto& q = examQs[examI];
      if (a.a >= (int)q.choices.size()) break;
      examAns[examI] = q.choices[a.a];
      dirtyOva = true;
      redraw();
      delay(250);
      examNext();
      break;
    }
    case ui::Act::GameSkip:
      if (game == Game::Exam && !gameDone) examNext();
      break;
    case ui::Act::GamePrev:   // testprovet: backa en fråga (svaret ligger kvar och kan ändras)
      if (game == Game::Exam && !gameDone && examI > 0) { examI--; examSpoken = examI; dirtyOva = true; }
      break;
    case ui::Act::GameLeft:
      if (game == Game::Match && a.a < (int)matched.size() && !matched[a.a]) { selL = a.a; dirtyOva = true; }
      break;
    case ui::Act::GameRight: {
      if (game != Game::Match || a.a >= (int)rightOrder.size()) break;
      int j = rightOrder[a.a];
      if (matched[j] || selL < 0) break;
      if (j == selL) {
        matched[j] = true;
        SFX_OK();
        if (std::all_of(matched.begin(), matched.end(), [](bool b) { return b; })) {
          matchSecs = (millis() - matchStart) / 1000;
          SFX_DONE();
          gameDoneReport("match");
          setLast(4, String(matchSecs) + " s");
        }
      } else {
        gWrongA = selL;
        gWrongB = a.a;
        gWrongUntil = millis() + 600;
        SFX_BAD();
      }
      selL = -1;
      dirtyOva = true;
      break;
    }
    case ui::Act::GameStep: {
      if (game != Game::Order || seqs.empty()) break;
      auto& sq = seqs[seqI];
      size_t k = a.a;
      if (placed >= (int)sq.steps.size() || k >= shownSteps.size()) break;
      if (shownSteps[k] == placed) {
        placed++;
        shownSteps.erase(shownSteps.begin() + k);
        if (placed >= (int)sq.steps.size()) { SFX_DONE(); sayAloud("Rätt ordning! " + sq.why); } else SFX_OK();
      } else {
        gWrongA = k;
        gWrongUntil = millis() + 600;
        SFX_BAD();
      }
      dirtyOva = true;
      break;
    }

    // --- Läxor
    case ui::Act::HwOpen:
      if (a.a < (int)hws.size()) { openHomework(hws[a.a]); hwBackTo = Screen::HwList; }
      break;
    case ui::Act::HwBack:
      if (listening) listenStop(true);
      showScreen(hwBackTo);
      break;
    case ui::Act::HwPlay:
      if (sents.empty()) break;
      ovaMessage = "";
      if (listening) listenStop(true); else { withQ = false; listenStart(); }
      dirtyOva = true;
      break;
    case ui::Act::HwPlayQ:
      if (sents.empty() || listening) break;
      ovaMessage = "";
      withQ = true;
      listenStart();
      dirtyOva = true;
      break;
    case ui::Act::HwQChoice: {
      if (!qMode || qPick >= 0 || qI >= (int)qList.size() || a.a >= (int)qList[qI].choices.size()) break;
      auto& q = qList[qI];
      qPick = a.a;
      qPickAt = millis();
      bool right = q.choices[a.a] == q.answer;
      sayStop();
      if (right) SFX_OK(); else SFX_BAD();
      // svaret sparas med läxan: fel hamnar i "svårt just nu" och övas tills det sitter
      api("POST", "/api/homework/" + String(hwCur.id) + "/listen-answer",
          "{\"question\":\"" + jsonEscape(q.question) + "\",\"answer\":\"" + jsonEscape(q.answer) + "\",\"correct\":" + (right ? "true" : "false") + "}",
          nullptr);
      dirtyOva = true;
      break;
    }
    case ui::Act::HwQSkip:
      if (qMode && listenSkip) endListenQs();
      break;
    case ui::Act::HwPrev: {
      if (sents.empty()) break;
      bool was = listening;
      listenStop(false);
      listenDone = false;
      int ch = chapterOf(listenPos);
      int first = 0;
      for (size_t i = 0; i < sents.size(); i++) if (sents[i].matId == chapterIds[ch]) { first = i; break; }
      if (listenPos - first <= 1 && ch > 0) {   // redan i början: sidan innan
        for (size_t i = 0; i < sents.size(); i++) if (sents[i].matId == chapterIds[ch - 1]) { first = i; break; }
      }
      listenPos = first;
      fetchPos = listenPos;
      listenSave();
      if (was) listenStart();
      dirtyOva = true;
      break;
    }
    case ui::Act::HwNext: {
      if (sents.empty()) break;
      bool was = listening;
      listenStop(false);
      int ch = chapterOf(listenPos);
      if (ch + 1 < (int)chapterIds.size()) {
        for (size_t i = 0; i < sents.size(); i++) if (sents[i].matId == chapterIds[ch + 1]) { listenPos = i; break; }
        listenDone = false;
      }
      fetchPos = listenPos;
      listenSave();
      if (was) listenStart();
      dirtyOva = true;
      break;
    }

    // --- Plan
    case ui::Act::PlanPrev: if (planDay > 0) { planDay--; dirtyOva = true; } break;
    case ui::Act::PlanNext: if (planDay + 1 < (int)planDays.size()) { planDay++; dirtyOva = true; } break;
    case ui::Act::PlanRow:
    case ui::Act::PlanListenQ:
    case ui::Act::PlanCheck: {
      if (a.a >= (int)planShown.size()) break;
      auto& r = planRows[planShown[a.a]];
      // Tryck på ett läsmoment: läs upp sidorna. Bocken bockar alltid av.
      if (a.act == ui::Act::PlanRow && isReadRow(r) && r.hwId) { openReading(r); break; }
      if (a.act == ui::Act::PlanListenQ && isReadRow(r) && r.hwId) { openReading(r, true); break; }
      if (a.act == ui::Act::PlanListenQ) break;
      // Tryck på en övning ("Gör ett snabbquiz"): starta den för läxan
      if (a.act == ui::Act::PlanRow && r.hwId && !r.done && planExercise(r).length()) {
        String kind = planExercise(r);
        if (kind == "exam") {   // testprovet är ett eget pass
          pendingKind = kind;
          pendingHw = r.hwId;
          pendingPractice = true;
          practicePlanItem = r.id;
        } else {
          mixStart(r, kind);
        }
        break;
      }
      if (r.done) {   // bocken på en avbockad rad: fråga om klarmarkeringen ska bort
        if (a.act == ui::Act::PlanCheck) {
          pendingDoneId = r.id;
          ui::confirm("Ta bort klarmarkering?", S(r.task) + "\n" + ui::tr("Räknas som inte gjort, poängen tas bort."), "Inte gjort", ui::Act::PlanUndoYes, "Behåll");
        }
        break;
      }
      // Fråga först, så att man inte bockar av av misstag
      pendingDoneId = r.id;
      ui::confirm("Klarmarkera?", S(r.task) + "\n" + std::to_string(r.minutes) + " min", "Klar", ui::Act::PlanDoneYes, "Inte än", true);
      break;
    }
    case ui::Act::CelebrateDone:
      if (screen == Screen::Game) gameExit();   // provresultatet o.d. är läst – till planen
      showScreen(Screen::Plan, true);
      break;
    case ui::Act::PlanUndoYes: {
      long id = pendingDoneId;
      pendingDoneId = 0;
      for (auto& r : planRows) {
        if (r.id != id || !r.done) continue;
        if (api("POST", "/api/plan/items/" + String(r.id) + "/undo", "", nullptr) == 200) r.done = false;
        break;
      }
      dirtyOva = true;
      break;
    }
    case ui::Act::PlanDoneYes: {
      long id = pendingDoneId;
      pendingDoneId = 0;
      if (!id) break;
      for (auto& r : planRows) {
        if (r.id != id || r.done) continue;
        if (api("POST", "/api/plan/items/" + String(r.id) + "/done", "", nullptr) == 200) {
          r.done = true;
          SFX_OK();
        }
        break;
      }
      dirtyOva = true;
      break;
    }

    // --- Chat
    case ui::Act::CoachStart: sendButton(sessionActive ? "double" : "click"); break;
    case ui::Act::CoachEnd: stopPlayback(); sendButton("long"); break;
    default: break;
  }
}

// ---------------------------------------------------------------- LVGL: skärm och pekskärm
static void lvFlush(lv_display_t* d, const lv_area_t* a, uint8_t* px) {
  int w = a->x2 - a->x1 + 1, h = a->y2 - a->y1 + 1;
  M5.Display.startWrite();
  M5.Display.pushImage(a->x1, a->y1, w, h, (const lgfx::rgb565_t*)px);
  M5.Display.endWrite();
  lv_display_flush_ready(d);
}

static void lvTouch(lv_indev_t*, lv_indev_data_t* data) {
  data->point.x = touchX;
  data->point.y = touchY;
  data->state = touchDown && !swallowTouch ? LV_INDEV_STATE_PRESSED : LV_INDEV_STATE_RELEASED;
}

static uint32_t lvTick() { return millis(); }

static void setupLvgl() {
  lv_init();
  lv_tick_set_cb(lvTick);
  W = M5.Display.width();
  H = M5.Display.height();
  lvDisp = lv_display_create(W, H);
  // Två bitar på 1/10 av skärmen i PSRAM. Det interna minnet behövs till WiFi (ESP32-C6 över SDIO).
  size_t bytes = W * (H / 10) * 2;
  uint8_t* b1 = (uint8_t*)heap_caps_malloc(bytes, MALLOC_CAP_SPIRAM | MALLOC_CAP_8BIT);
  uint8_t* b2 = (uint8_t*)heap_caps_malloc(bytes, MALLOC_CAP_SPIRAM | MALLOC_CAP_8BIT);
  lv_display_set_buffers(lvDisp, b1, b2, bytes, LV_DISPLAY_RENDER_MODE_PARTIAL);
  lv_display_set_flush_cb(lvDisp, lvFlush);
  lv_indev_t* touch = lv_indev_create();
  lv_indev_set_type(touch, LV_INDEV_TYPE_POINTER);
  lv_indev_set_read_cb(touch, lvTouch);
  ui::init();
  ui::setBrand(LOGO_PNG, LOGO_PNG_LEN, AVATAR_PNG, AVATAR_PNG_LEN);
}

// ---------------------------------------------------------------- start
static String wifiSsidSaved() {
  String s = prefs.getString("wifiSsid", "");
  return s.length() ? s : String(PLUGGIS_WIFI_SSID);
}
static String wifiPassSaved() {
  return prefs.getString("wifiSsid", "").length() ? prefs.getString("wifiPass", "") : String(PLUGGIS_WIFI_PASS);
}

static void connectWifi() {
#if defined(BOARD_SDIO_ESP_HOSTED_CLK)
  WiFi.setPins(BOARD_SDIO_ESP_HOSTED_CLK, BOARD_SDIO_ESP_HOSTED_CMD, BOARD_SDIO_ESP_HOSTED_D0,
               BOARD_SDIO_ESP_HOSTED_D1, BOARD_SDIO_ESP_HOSTED_D2, BOARD_SDIO_ESP_HOSTED_D3,
               BOARD_SDIO_ESP_HOSTED_RESET);
#else
  // Tab5: ESP32-C6 (WiFi) sitter på SDIO2
  WiFi.setPins(GPIO_NUM_12, GPIO_NUM_13, GPIO_NUM_11, GPIO_NUM_10, GPIO_NUM_9, GPIO_NUM_8, GPIO_NUM_15);
#endif
  WiFi.mode(WIFI_STA);
  WiFi.setAutoReconnect(true);
  WiFi.begin(wifiSsidSaved().c_str(), wifiPassSaved().c_str());
}

// Stänger högtalare och mikrofon innan omstart, så att ljudchippet inte fastnar i ett halvt läge.
static void quietRestart() {
  M5.Speaker.stop();
  M5.Speaker.end();
  M5.Mic.end();
  delay(100);
  ESP.restart();
}

void setup() {
  auto m5cfg = M5.config();
  m5cfg.serial_baudrate = 115200;
  M5.begin(m5cfg);
  M5.Display.setRotation(1);   // liggande
  M5.Display.setBrightness(cfg.bright);
  prefs.begin("pluggis", false);
  loadCfg();
  volume = prefs.getInt("volume", PLUGGIS_VOLUME);
  setupLvgl();
  fetchLock = xSemaphoreCreateMutex();
  // Uppläsningen hämtar ljud i en egen tråd. Räcker inte det interna minnet läggs dess stack i PSRAM.
  lvPumpLock = xSemaphoreCreateMutex();
  xTaskCreatePinnedToCore(lvPumpTask, "pluggis-lvpump", 6144, nullptr, 1, nullptr, 0);
  if (xTaskCreatePinnedToCore(fetchTask, "pluggis-fetch", 12288, nullptr, 1, nullptr, 0) != pdPASS) {
    Serial.printf("[pluggis] uppläsningens tråd: för lite internt minne (%u byte) – försöker med PSRAM\n",
                  (unsigned)heap_caps_get_free_size(MALLOC_CAP_INTERNAL));
    if (xTaskCreatePinnedToCoreWithCaps(fetchTask, "pluggis-fetch", 12288, nullptr, 1, nullptr, 0, MALLOC_CAP_SPIRAM) != pdPASS) {
      Serial.println("[pluggis] uppläsningens tråd kunde inte starta");
      lastError = "uppläsningen startade inte (minnet)";
    }
  }
  bootStart = millis();
  dirtyAll = true;
  redraw();

  recBuf = (int16_t*)heap_caps_malloc(44 + REC_MAX_SAMPLES * 2, MALLOC_CAP_SPIRAM | MALLOC_CAP_8BIT);
  if (!recBuf) Serial.println("[pluggis] kunde inte reservera minne för inspelning");

  // Ljudchippet (ES8388) och förstärkaren ligger kvar i sitt gamla läge efter en mjuk omstart
  // (OTA, "Starta om"). Stäng av allt, vänta in chippet och starta ljudet på nytt – två gånger
  // om det behövs – så att ljudet fungerar utan att man måste bryta strömmen.
  M5.Mic.end();
  for (int i = 0; i < 2; i++) {
    M5.Speaker.end();
    delay(120);
    if (M5.Speaker.begin()) break;
    Serial.println("[pluggis] högtalaren startade inte – försöker igen");
    delay(250);
  }
  M5.Speaker.setVolume(volume);
  M5.Speaker.setChannelVolume(7, 110);   // effektljuden (pling) lägre än talet

  lastActivity = millis();
  bootStart = millis();
  Serial.printf("[pluggis] startar: WiFi \"%s\", server %s:%d, %s\n", wifiSsidSaved().c_str(), cfg.host.c_str(), cfg.port,
                cfg.code ? "med elevkod" : cfg.device.c_str());
  connectWifi();   // sist, som i den gamla firmware: WiFi-chippet (ESP32-C6) behöver hinna starta efter M5.begin()
  configTzTime("CET-1CEST,M3.5.0,M10.5.0/3", "pool.ntp.org", "time.google.com");   // för "Idag"/"Imorgon"
  connectServer();
  ws.onEvent(onWs);
  ws.setReconnectInterval(3000);
  ws.enableHeartbeat(20000, 5000, 2);
}

// ---------------------------------------------------------------- stäng av när den inte används
static void markActive() {
  lastActivity = millis();
  if (idleWarned) { idleWarned = false; M5.Display.setBrightness(cfg.bright); ui::idleWarning(false); }
}

/**
 * Minuter till nästa påminnelse (pluggtiden, eller knuffen två timmar senare) på en pluggdag, och när. -1 = okänt.
 * Räknar från "nu"; en påminnelse som redan varit idag räknas inte.
 */
static int minutesToReminder(struct tm& at) {
  struct tm now;
  if (studyMin < 0 || !getLocalTime(&now, 0)) return -1;
  for (int day = 0; day < 8; day++) {
    struct tm d = now;
    d.tm_mday += day;
    d.tm_hour = 0; d.tm_min = 0; d.tm_sec = 0;
    mktime(&d);
    int dow = (d.tm_wday + 6) % 7;   // 0 = måndag
    if (!(studyDaysMask & (1 << dow))) continue;
    for (int m : {studyMin, studyMin + 120}) {
      struct tm t = d;
      t.tm_min = m;
      time_t when = mktime(&t);
      double diff = difftime(when, mktime(&now)) / 60.0;
      if (diff >= 0) { at = t; return (int)diff; }
    }
  }
  return -1;
}

/** Sov på riktigt och vakna tre minuter före påminnelsen (RTC-larm). Kommer tillbaka bara om det inte gick. */
static void sleepUntilReminder(struct tm at) {
  struct tm now;
  if (!getLocalTime(&now, 0) || !M5.Rtc.isEnabled()) return;
  // RTC:n får rätt tid (lokal tid) innan larmet sätts
  M5.Rtc.setDateTime(m5::rtc_datetime_t(
      m5::rtc_date_t(now.tm_year + 1900, now.tm_mon + 1, now.tm_mday, now.tm_wday),
      m5::rtc_time_t(now.tm_hour, now.tm_min, now.tm_sec)));
  at.tm_min -= 3;
  mktime(&at);
  Serial.printf("[pluggis] sover – larmet ställt på %02d:%02d (påminnelsen)\n", at.tm_hour, at.tm_min);
  M5.Display.setBrightness(0);
  delay(200);
  // Larm bara på klockslaget: Tab5 vaknar nästa gång klockan är det (en dag utan plugg somnar den om)
  M5.Power.timerSleep(m5::rtc_time_t(at.tm_hour, at.tm_min, 0));
}

static void goToSleep() {
  // Spara det som pågår innan strömmen går
  if (screen == Screen::HwDetail) listenStop(true);
  if (screen == Screen::OvaCard || screen == Screen::Game) practiceEnd();
  stopPlayback();
  sayStop();
  if (fz.on) { focusPracticeEnd(); fz = FocusState(); }
  // På laddaren under pluggtid: klockan i stället
  if (clockHours() && onUsb()) { clockEnter(); return; }
  if (!onUsb()) {
    // På batteri: nära pluggtiden släcks bara skärmen (påminnelsen ska komma fram), annars sover den till dess
    struct tm at;
    if (minutesToReminder(at) > 3) sleepUntilReminder(at);
  }
  Serial.println("[pluggis] inaktiv – stänger av");
  M5.Display.setBrightness(0);
  delay(200);
  M5.Power.powerOff();
  // Går det inte att stänga av så sitter den på USB-ström: klockan under pluggtid, annars släckt tills man trycker
  delay(1500);
  if (clockHours()) { clockEnter(); return; }
  asleep = true;
  idleWarned = false;
  ui::idleWarning(false);
}

// Knappen "Stäng av": helt avstängd, så att ljudchippet startar rent nästa gång.
static void powerOffNow() {
  if (fz.on) { focusPracticeEnd(); fz = FocusState(); }
  stopPlayback();
  sayStop();
  ui::buildMessage("Stänger av ...", true);
  lv_refr_now(lvDisp);
  delay(400);
  M5.Speaker.stop();
  M5.Speaker.end();
  M5.Mic.end();
  M5.Display.setBrightness(0);
  delay(200);
  M5.Power.powerOff();
  // Kommer vi hit sitter den på USB-ström och går inte att stänga av
  delay(1500);
  M5.Speaker.begin();
  M5.Speaker.setVolume(volume);
  M5.Speaker.setChannelVolume(7, 110);
  M5.Display.setBrightness(cfg.bright);
  ui::buildMessage("Tab5 får ström från USB-sladden och kan inte stängas av. Dra ur sladden eller håll in strömknappen.", false);
  lv_refr_now(lvDisp);
  delay(4000);
  markActive();
  dirtyAll = true;
}

static void checkIdle(bool touched) {
  if (cfg.idleMin <= 0) return;
  if (asleep) {
    if (touched) { asleep = false; M5.Display.setBrightness(cfg.bright); markActive(); dirtyAll = true; return; }
    // Skärmen släckt på batteri i väntan på påminnelsen: när den (och knuffen) passerat, sov till nästa
    static uint32_t lastCheck = 0;
    if (!onUsb() && millis() - lastCheck > 60000) {
      lastCheck = millis();
      struct tm at;
      if (minutesToReminder(at) > 3) sleepUntilReminder(at);
    }
    return;
  }
  if (clockOn) return;
  bool busy = (fz.on && !fz.paused && !fz.done) || sessionActive || recording || thinking || listening || M5.Speaker.isPlaying() || !playQueue.empty() ||
              makeBusy.length() || (gameMsg.length() && gameMsg.endsWith("..."));
  if (touched || busy) { markActive(); return; }
  uint32_t idle = millis() - lastActivity, limit = (uint32_t)cfg.idleMin * 60000;
  if (!idleWarned && idle > limit - 30000) {
    idleWarned = true;
    M5.Display.setBrightness(60);
    ui::idleWarning(true);
  }
  if (idle > limit) goToSleep();
}

void loop() {
  if (cheerSayAt && (int32_t)(millis() - cheerSayAt) >= 0) {
    cheerSayAt = 0;
    if (!recording && !listening && !playing.data) sayAloud(cheerSay, ui::isEnglish() ? "en" : nullptr);
  }
  M5.update();
  ws.loop();

  // Pekskärmen: LVGL läser läget härifrån (lvTouch)
  auto t = M5.Touch.getDetail();
  touchDown = t.isPressed();
  if (touchDown) { touchX = t.x; touchY = t.y; }
  if (swallowTouch && !touchDown) swallowTouch = false;

  // Kommer WiFi inte upp: börja om anslutningen var 20:e sekund
  static uint32_t wifiTry = millis();
  if (WiFi.status() == WL_CONNECTED || wifiTryAt || wifiScanning) wifiTry = millis();
  else if (millis() - wifiTry > 20000) {
    wifiTry = millis();
    Serial.println("[pluggis] inget WiFi – försöker igen");
    WiFi.disconnect();
    WiFi.begin(wifiSsidSaved().c_str(), wifiPassSaved().c_str());
  }
  pumpWifi();

  static wl_status_t lastWifi = WL_IDLE_STATUS;
  if (WiFi.status() != lastWifi) {
    lastWifi = WiFi.status();
    dirtyTop = true;
    Serial.printf("[pluggis] WiFi-status %d, ledigt internt minne %u byte\n", (int)lastWifi,
                  (unsigned)heap_caps_get_free_size(MALLOC_CAP_INTERNAL));
  }

  static bool firstOva = false;
  if (!firstOva && WiFi.status() == WL_CONNECTED) {
    firstOva = true;
    if (screen == Screen::OvaList) showScreen(Screen::OvaList, true);
  }
  if (booting) {
    // klar när WiFi är uppe och läxorna hämtats (eller det gått att svara att något är fel)
    if (WiFi.status() == WL_CONNECTED && decksLoaded) { booting = false; ui::hideBoot(); dirtyAll = true; playMelody(MEL_HELLO, 5); }
    else {
      static uint32_t lastBootText = 0;
      if (millis() - lastBootText > 500) { lastBootText = millis(); drawBoot(); }
      // försök hämta läxorna igen om första försöket misslyckades
      static uint32_t lastRetry = 0;
      if (WiFi.status() == WL_CONNECTED && firstOva && !decksLoaded && millis() - lastRetry > 5000) { lastRetry = millis(); showScreen(Screen::OvaList, true); }
      lv_timer_handler();
      ui::Action ba;
      while (ui::poll(ba))
        if (ba.act == ui::Act::WifiOpen) { booting = false; ui::hideBoot(); openWifi(); }
      delay(2);
      return;
    }
  }

  if (t.wasPressed() && clockOn) {
    swallowTouch = true;   // trycket väcker bara, gör inget annat
    clockLeave();
    ui::clearQueue();
    return;
  }
  if (t.wasPressed() && (asleep || idleWarned)) {
    swallowTouch = true;   // trycket väcker bara, gör inget annat
    checkIdle(true);
    ui::clearQueue();
    return;
  }
  if (t.wasPressed() && focusDim) {
    focusDim = false;
    M5.Display.setBrightness(cfg.bright);
    lastTouchAt = millis();
  }
  clockLoop();
  if (clockOn) { lv_timer_handler(); delay(20); return; }
  focusLoop();
  checkIdle(t.wasPressed() || t.isPressed());

  lv_timer_handler();
  ui::Action act;
  while (ui::poll(act)) onAction(act);

  if (recording) {
    pumpRecording();
    bool released = t.isReleased() || t.wasReleased() || !touchDown;
    if (released || millis() - recStarted > 30000) stopRecording(true);
  }

  pumpPlayback();
  pumpListening();
  pumpSay();
  pumpMelody();
  if (screen == Screen::OvaList && decksLoaded && !makeBusy.length() && !makeList.empty() && mkTopicsFor != makeList[makeIdx].id) {
    long id = makeList[makeIdx].id;
    redraw();   // "Letar delområden ..."
    JsonDocument t;
    mkTopics.clear();
    if (api("GET", "/api/homework/" + String(id) + "/topics", "", &t, 60000) == 200)
      for (JsonVariant v : t["topics"].as<JsonArray>()) mkTopics.push_back(clean(v.as<const char*>()));
    mkBookQs = 0;
    JsonDocument bq;
    if (api("GET", "/api/homework/" + String(id) + "/book-questions", "", &bq, 60000) == 200)
      mkBookQs = bq["questions"].as<JsonArray>().size();
    mkTopicsFor = id;
    mkFocus = 0;
    dirtyOva = true;
  }
  if (pendingPractice) {
    pendingPractice = false;
    markActive();
    showScreen(Screen::OvaList, true);   // laddar läxor och kortlekar
    int idx = -1;
    for (size_t i = 0; i < makeList.size(); i++) if (makeList[i].id == pendingHw) idx = i;
    if (idx >= 0) {
      makeIdx = idx;
      if (pendingKind == "quiz" || pendingKind == "cloze" || pendingKind == "vocab") makeQuiz(pendingHw, pendingKind.c_str());
      else startGame(pendingKind == "explain" ? 2 : pendingKind == "exam" ? 3 : pendingKind == "match" ? 4 : 5, pendingHw, makeList[idx].label);
    }
    dirtyAll = true;
  }
  examSpeak();
  if (wsUp && !meLoaded) {
    meLoaded = true;
    JsonDocument me;
    if (api("GET", "/api/chat/me", "", &me) == 200) {
      pointsOn = me["pointsEnabled"] | false;
      readChoices = me["readChoices"] | true;
      listenSkip = me["listenSkip"] | true;
      String st = me["studyTime"] | "";
      if (st.length() >= 4) {
        studyMin = st.substring(0, st.indexOf(':')).toInt() * 60 + st.substring(st.indexOf(':') + 1).toInt();
        int mask = 0;
        for (JsonVariant d : me["studyDays"].as<JsonArray>()) { int v = d.as<int>(); if (v >= 1 && v <= 7) mask |= 1 << (v - 1); }
        if (mask) studyDaysMask = mask;
        prefs.putInt("studyMin", studyMin);
        prefs.putInt("studyDays", studyDaysMask);
      }
      // elevens språk (föräldravyn → Eleven → Coachen): sparas så att startskärmen också blir rätt
      bool en = String((const char*)(me["language"] | "sv")) == "en";
      if (en != ui::isEnglish()) { ui::setEnglish(en); prefs.putString("lang", en ? "en" : "sv"); dirtyAll = true; }
      studentName = me["name"] | "";
      Serial.printf("[pluggis] inloggad som %s (%s)\n", studentName.c_str(), (const char*)(me["deviceId"] | ""));
    }
    dirtyTop = true;
  }
  tickPractice();
  firmwareConfirm();

  static uint32_t lastBattery = 0;
  if (!lastBattery || millis() - lastBattery > 30000) {
    lastBattery = millis();
    int lvl = M5.Power.getBatteryLevel();
    bool ch = M5.Power.isCharging() == m5::Power_Class::is_charging;
    if (lvl > 100) lvl = 100;
    if (lvl != batteryLevel || ch != batteryCharging) { batteryLevel = lvl; batteryCharging = ch; dirtyTop = true; }
  }

  // Nedräkning och "fel"-blinkningar i spelen
  static uint32_t lastTick = 0;
  if (millis() - lastTick > 400) {
    lastTick = millis();
    static bool wasWrong = false;
    bool wrongNow = millis() < gWrongUntil;
    if (wasWrong && !wrongNow && screen == Screen::Game) dirtyOva = true;
    wasWrong = wrongNow;
    if (sessionActive) dirtyTimer = true;
  }
  if (dirtyAll || dirtyTop || dirtyMain || dirtyTimer || dirtyOva) redraw();
  delay(2);
}
