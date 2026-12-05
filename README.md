<p align="center"><img src="docs/brand/pluggis-banner.png" width="600" alt="Pluggis – snap the pages, get a study plan"></p>

# Pluggis

[![build](https://github.com/ostbergjohan/pluggis/actions/workflows/build.yml/badge.svg)](https://github.com/ostbergjohan/pluggis/actions/workflows/build.yml) [![docker](https://github.com/ostbergjohan/pluggis/actions/workflows/docker.yml/badge.svg)](https://github.com/ostbergjohan/pluggis/actions/workflows/docker.yml)

An AI study buddy for any student who needs help getting started and planning their studying: a student chat on
the phone (as an app on the home screen) and a parent view in the browser. It's designed with ADHD in mind, and
what helps there – a clear plan, one step at a time, short tasks, read-aloud – helps most students. The brain is Claude, which coaches with questions instead of ready-made answers and
helps the student get started, keep time and take one step at a time – with a study plan, flashcards,
reminders, points and read-aloud. The coach's way of answering follows the ADHD-friendly rules of the
[i-have-adhd](https://github.com/ayghri/i-have-adhd) Claude skill (next step first, one thing at a time, no filler),
rewritten for a Swedish voice coach (see [Thanks](#thanks)).

**Study without the phone:** Pluggis also runs on a small desk screen, the
[M5Stack Tab5](#the-desk-screen-m5stack-tab5). It does only studying – the plan, listening, exercises, mock tests,
the coach and a focus timer – with no apps, games, social media or notifications. The phone can stay in another room
while the student studies, and the Tab5 stands on the desk as a clock when it's charging.

<p align="center"><img src="docs/screenshots/tab5/plan.png" width="420" alt="The Tab5 desk screen: today's plan with Listen and Start"></p>

## How it works

1. **Homework and tests come in** from the school's calendar – InfoMentor or any other service that offers a
   calendar subscription (iCal/webcal link or an .ics file: Google Classroom, Microsoft Teams/Outlook, Schoolsoft,
   Unikum, Vklass …) – or from a screenshot of the weekly plan, a file or pasted text.
2. **Just photograph the book pages with your phone** – open the homework or test in the app, tap *📷 Lägg till sidor eller filer* (add pages or files),
   take one photo per page (no scanner, no typing). Word, PowerPoint, PDF and screenshots work too. Claude reads the photos –
   text, book page numbers, sections and concepts – and they become the **material**: what's included, what gets
   read aloud, and what every exercise is made from.
3. **Pluggis makes the plan – when and what to study.** From the material and the date, Claude spreads the work over
   the student's study days, within the daily max: which pages to read which day ("Läs s. 40–45"), practice sessions
   in between, repetition and a mock test before the test, with everything new done 1–2 days before. One block per
   subject per day, 15–25 minute tasks, every study day filled up to the daily max you set – and when time runs
   short before a test, the last days go up to 2 hours. What's behind is replanned every night.
4. **The student follows the plan** in the app or on the Tab5 desk screen (no phone, no distractions): 🎧 listen to the reading tasks, ▶ start the practice
   sessions, tick things off – with the coach to get started, reminders at study time, points and a weekly report for
   the parent.

Pluggis was built for a Swedish school, so the app, the Tab5 screen and the prompts are in Swedish by default.
A student can be switched to **English** (see [Language](#language)).

> The interface is in Swedish by default and in English for students switched to English. UI labels are quoted in
> Swedish in this document (the default), with the English meaning where it isn't obvious (e.g. *Öva* = Practise,
> *Läxor* = Homework, *Plan* = Plan).

## What's included

| Part | Status |
|---|---|
| **Study plan: when and what to study**, day by day from the material and the date, within the daily max, replanned every night | ✅ |
| **Photos of the book's pages as material** (also Word, PowerPoint, PDF, screenshots): read by Claude with page numbers, read aloud, used for every exercise | ✅ |
| Coach with Claude + tools (start/end sessions, save/list/complete homework) | ✅ |
| Study sessions with a timer owned by the backend | ✅ |
| Photo → Claude extracts tasks as JSON → saved as homework | ✅ |
| Flashcards: generate from a topic, text or photo, Leitner repetition, voice quiz, Anki export | ✅ |
| Points for studying with streaks and optional weekly pocket money (weekly cap) | ✅ |
| Day-by-day study plan based on what's included (pages, chapters, concepts), replanning | ✅ |
| Reminders in the chat (at study time + evening nudge, "test tomorrow") | ✅ |
| Homework in via any school calendar subscription (iCal/webcal – InfoMentor, Google Classroom, Teams …), .ics file, screenshot, Word, PDF or pasted text | ✅ |
| Material on homework/tests (screenshot, Word, PowerPoint, PDF, text – PowerPoint is made into a PDF on the server with LibreOffice, so diagrams and pictures come along; without LibreOffice only the text and speaker notes are read) → contents, new plan, optional flashcards | ✅ |
| Student chat on the phone: chat, plan, homework, material, flashcards and points | ✅ |
| Parent view: an overview of how it's going (one card per upcoming test), homework, plan (drag and drop), flashcards, points, cost, statistics, several students | ✅ |
| 🎧 Listen with questions: two short questions after each page or section while listening (app and Tab5) | ✅ |
| Questions from the book ("Test yourself") picked out of the material: used in mock tests and quizzes, and as their own exercise | ✅ |
| Login: parent view with a password, student chat and Tab5 with the student's code | ✅ |
| Prometheus metrics for Claude latency and tokens | ✅ |
| Audio: KB-Whisper (speech to text) + Piper (text to speech), read aloud sentence by sentence | ✅ |
| Model per job (Haiku 5.5 for voice, Sonnet 5.5 for plans/cards/photos), prompt caching | ✅ |
| Google Calendar: the plan as sessions in the student's calendar | ✅ |
| Plan from the material: reading time per page, only homework with contents is planned | ✅ |
| From the plan: 🎧 listen to the pages of a reading task, ▶ start the exercise (app and Tab5) | ✅ |
| Book page numbers on material (read by Claude, can be corrected by hand, spreads 182–183) | ✅ |
| English per student: the coach, plans, exercises, voice, speech recognition, the student app and the Tab5 in English; the parent view in Swedish or English | ✅ |
| Desk screen M5Stack Tab5: practise, chat, homework, plan, focus timer, clock on the charger, WiFi and settings on screen ([firmware/tab5](firmware/tab5)) | ✅ |

## What it looks like

The student app on an iPhone, here for a student using English, in dark mode (test data). Swedish is the default.

<table>
  <tr>
    <td align="center"><img src="docs/screenshots/plan.png" width="220" alt="The plan: what to study today"><br><sub>The plan: what to study today</sub></td>
    <td align="center"><img src="docs/screenshots/photo-pages.png" width="220" alt="Photograph the book pages with the phone"><br><sub>Photograph the book pages with the phone</sub></td>
    <td align="center"><img src="docs/screenshots/test-material.png" width="220" alt="The test with its material, read aloud"><br><sub>The test with its material, read aloud</sub></td>
  </tr>
  <tr>
    <td align="center"><img src="docs/screenshots/practice-session.png" width="220" alt="▶ Start: a practice session with a timer"><br><sub>▶ Start: a practice session with a timer</sub></td>
    <td align="center"><img src="docs/screenshots/mock-test-result.png" width="220" alt="Mock test: result and what to check again"><br><sub>Mock test: result and what to check again</sub></td>
    <td align="center"><img src="docs/screenshots/chat.png" width="220" alt="Chat with the coach"><br><sub>Chat with the coach</sub></td>
  </tr>
</table>

**On a computer** (or an iPad in landscape) the space is used better: the tabs become a side menu, the content is
centred and today's plan and "on the way to" are shown next to the chat.

**The parent view** – the overview answers "how is it going?": what needs you, one card per upcoming test (plan
done, % right, what's hard right now – tap it to see the questions), today's plan and what's coming. Questions per
homework, recent sessions and charts are on a separate *Statistik* tab. On the phone the
menu sits at the bottom like an app.

<img src="docs/screenshots/admin-overview.png" width="720" alt="The parent view: overview with what needs you, one card per upcoming test and today's plan">

## Addresses and home screen apps

Pluggis runs on your computer/server and is reached from phones on the same network (home WiFi, or Tailscale/VPN
from outside). Replace `<server>` with the computer's address – on Linux, `hostname -I` shows it (e.g. `192.168.1.20`).

| What | Address | For |
|---|---|---|
| **Start page** | `http://<server>:8080/` | Everyone: the student enters their code, parents log in or create an account for a new family. |
| **Parent view (admin)** | `http://<server>:8080/admin` | Parents: homework, plan, students, settings, keys, guide (?). Log in with email and password. |
| **Student app** | `http://<server>:8080/elev` | The student. Log in with the student's 10-character code. (`/chat.html` works too.) |
| **The student's personal link** | `http://<server>:8080/elev#k=CODE` | Logs in directly. Copy/share it under admin → System → Students. |

Student apps installed while the student app was on `/` keep working: the start page sends them on to `/elev`.

### Add as an app – iPhone

Do it for the student chat on the student's phone, and for admin on yours.

1. Open the link in **Safari** (it has to be Safari).
2. Tap **Share** (the square with an arrow pointing up) at the bottom.
3. Choose **Add to Home Screen** (scroll down if you can't see it), and tap **Add**.
4. The icon is called *Pluggis* (student chat) or *Pluggis admin* and opens full screen like a normal app.

The home screen app has its own login, separate from Safari: if the student is asked for the code the first time,
enter it once. New versions are fetched automatically when the app opens.

### Add as an app – Android

1. Open the link in **Chrome**.
2. Tap **⋮** (three dots top right).
3. Choose **Add to Home screen** (or **Install app** if that option is there), and confirm.
4. The *Pluggis* / *Pluggis admin* icon ends up on the home screen.

Over plain `http` it becomes a shortcut that opens in its own Chrome window; a full "installed app" needs https
(e.g. via Tailscale with HTTPS). Everything works the same.

### Icon and colours

The logo with the text *Pluggis* is the app icon and is shown on the login and the Tab5 start screen. Where it gets
too small for text (the header in chat and admin, favicon) the same logo without text is used
(`docs/brand/mark-512.png`). The figure in the speech bubble appears next to Pluggis' replies in the chat and on the
Tab5 chat tab. Originals in [`docs/brand/`](docs/brand/). The admin icon has a yellow ring so that it's different
from the student's. The colours are dark blue `#022153` and yellow `#FEC434`.
If you have already added the app to the home screen: remove it and add it again to get the new icon.

## Getting started

**Keys, tokens and accounts you need** (required/optional, where to get them, what they cost): see
[docs/configuration.md](docs/configuration.md).

Requires Java 21 and Maven.

```bash
cp .env.example .env        # fill in ANTHROPIC_API_KEY and PLUGGIS_ADMIN_PASSWORD
set -a; . ./.env; set +a
mvn spring-boot:run
```

Then open the parent view at **http://localhost:8080/admin** and log in with the password from
`PLUGGIS_ADMIN_PASSWORD`. The student app is at **http://localhost:8080/elev** (the start page at `/` links to both).

Data is stored in an H2 file under `./data`. Run with Postgres via `SPRING_PROFILES_ACTIVE=postgres`.

### Updating a server (Debian)

`scripts/update.sh` installs git if needed, fetches the latest `main` into `/srv/samba/share/pluggis` and runs
`docker compose down` + `docker compose up --build -d`. `.env`, `secrets/` and `data/` are never touched. The first
time (also works on a folder that already has a copy without git):

```bash
curl -fsSL https://raw.githubusercontent.com/ostbergjohan/pluggis/main/scripts/update.sh -o /tmp/update.sh
bash /tmp/update.sh
```

After that: `/srv/samba/share/pluggis/scripts/update.sh` (`--no-build` only fetches the code; another folder:
`PLUGGIS_DIR=/path`).

## Architecture

```
Student chat (phone) ── WebSocket + REST ──▶ Spring Boot "pluggis"
Tab5 (desk)          ── WebSocket + REST ──▶  │
Parent view (web)    ── REST ─────────────▶  ├─ coach/      Claude loop with tools + history
                                             ├─ homework/   homework, material, reading photos
                                             ├─ planning/   study plan, replanning, blocks per subject
                                             ├─ flashcards/ decks and repetition
                                             ├─ calendar/   school calendar (iCal) · gcal/ Google Calendar
                                             ├─ speech/     KB-Whisper + Piper / Azure
                                             └─ :9091/actuator/prometheus → Grafana
```

- **The prompts** are in `src/main/resources/prompts/` (in Swedish) – change the coach's tone and rules there.
- **The quick buttons** in the chat (start, quiz me, finish) become short messages to the coach,
  so the behaviour is controlled by the prompt.
- **Sessions and homework** are sent in the system prompt on every call, so the coach knows the situation
  even after a restart. The conversation itself is kept in memory and reset after 30 minutes of silence.

## Running on your Claude subscription (Claude Code)

Instead of an API key, Pluggis can run Claude via the official `claude -p` program (Claude Code), which then
draws from your Pro/Max subscription. Claude Code is already in the Docker image.

1. On your computer: install Claude Code and run `claude setup-token` (logs in in the browser and prints a token,
   valid for a year).
2. In `.env`: leave `ANTHROPIC_API_KEY` empty and set
   ```
   PLUGGIS_CLAUDE_BACKEND=claude-code
   CLAUDE_CODE_OAUTH_TOKEN=sk-ant-oat01-...
   ```
3. `docker compose up --build`. The log says "Claude körs via Claude Code" (Claude runs via Claude Code).

**Hybrid (recommended if you run on the subscription):** `PLUGGIS_CLAUDE_BACKEND=hybrid` and fill in both
`ANTHROPIC_API_KEY` and `CLAUDE_CODE_OAUTH_TOKEN`. The voice (the coach) then goes via the API key – fast and
streamed – while photos, plans, flashcards and material go on the subscription. If the subscription doesn't work
(limit reached, logged out) the job is done with the API key instead. Which jobs go via the API is controlled with
`PLUGGIS_CLAUDE_API_PURPOSES` (default `coach`).

**Switching mode in admin:** under **Cost** you choose *API key only*, *Hybrid* or *Subscription only*. The choice
takes effect immediately and is saved (also after a restart); `.env` is just the default. Modes that can't work
(e.g. the subscription without `CLAUDE_CODE_OAUTH_TOKEN`) are refused with an explanation. It also shows whether the
key, the token and the `claude` program are there, successful/failed calls via the subscription, the latest error
and how often hybrid has fallen back.

**The subscription's limits:** when Claude Code reports a limit (the 5-hour limit or the weekly limit), the Cost tab
shows how close it is, in percent, and when it resets, and the Overview warns when it's getting close or has been
reached. *🔄 Kolla nu* (check now) makes a small call via the subscription to update it. When the limit is reached the student
gets a friendly message with when it works again ("Pluggis har använt upp sin Claude-tid för en stund – det går igen
kl 15:00", Pluggis has used up its Claude time for now), unless hybrid
mode can take over with the API key. The percent is fetched from Anthropic's usage endpoint when it answers; with a
`setup-token` it often doesn't (403), and then only what Claude Code itself reports is shown.

Things to keep in mind:
- In `claude-code` mode replies are not streamed, and every call starts the program – expect about a second longer
  wait in voice.
- Pluggis shares the subscription's limits with your own use of Claude and Claude Code.
- Anthropic's terms: the subscription's limits apply to "ordinary, individual usage", and services for other users
  should use an API key. This is meant for personal use at home. Read the
  [terms](https://code.claude.com/docs/en/legal-and-compliance) and switch to an API key if they change.
- The token is personal – only put it in `.env`, never in git.

## Models and audio

| Job | Default | Why |
|---|---|---|
| Voice coach | Haiku 5.5, `effort: low`, thinking off | Fastest – every second is noticeable in voice |
| Photos/screenshots | Sonnet 5.5, `effort: medium` | Handwriting and tables |
| Study plans | Sonnet 5.5, `effort: medium` | Nobody waits in real time, quality matters more |
| Flashcards | Sonnet 5.5, `effort: medium` | Good cards need judgement |
| Mock tests | Opus 5.5, `effort: medium` | Questions over all the material and marking written answers; done rarely |

Change with `PLUGGIS_COACH_MODEL` etc. (see `.env.example`). The coach's fixed rules and the tools are cached
(prompt caching); only "the situation right now" and the conversation are sent in full every time.
The reply is streamed and split into sentences that are read aloud one at a time.

**Languages:** vocabulary, cards and homework material in Spanish, German, French and English are read aloud with
Azure's voice for the language (Elvira, Katja, Denise, Sonia) – in a language subject everything is read with that
language's voice, including the Swedish parts. Requires the Azure key below; without it the phone's voice for the
language is used in the app.

**Azure's Swedish voices (optional, free):** set `AZURE_SPEECH_KEY` and `AZURE_SPEECH_REGION` in `.env`
(a Speech resource on the *Free F0* tier – 0.5 million characters/month, can't be charged). Then Sofie, Hillevi and
Mattias are available under the student's settings → Voice, with Sofie as the default. Only the coach's reply text is
sent to Azure. If Azure fails (error or the monthly limit reached) Piper takes over automatically.

**The speech service** (`speech/`) runs locally: KB-Whisper small (the National Library of Sweden's Swedish Whisper)
via faster-whisper, a multilingual Whisper small for answers in English, Spanish, German and French, and Piper with a
Swedish and an English voice. Easiest:

```bash
docker compose up --build      # Pluggis + speech, open http://localhost:8080
```

In the student chat: choose the voice *Pluggis* under 🔊 for the server's voice.

## Language

Swedish is the default for everyone. A student can be switched to English (per student, nothing else changes):

- **The coach** replies in English, and plans, quizzes, explanations, mock tests and vocabulary are made in English.
  The prompts stay in Swedish; an English instruction is added last in the system prompt for that student.
- **The voice** is English (Azure en-GB, or Piper `en_GB-alba-medium` without Azure).
- **Speech recognition** goes to the multilingual Whisper instead of KB-Whisper.
- **The student app and the Tab5** show their texts in English (the interface is written in Swedish and translated
  when it's drawn: `static/i18n*.js` for the web, `firmware/tab5/src/lang_en.h` for the Tab5).
- **Where:** the parent view → the student's tab → Coach → *The student's language* (Svenska/English).
  Or `PUT /api/student` with `{"language":"en"}`; `GET /api/chat/me` shows it.
- **The parent view** has its own language choice: **SV/EN** top right, saved in the browser.

## Web interface

Served by the same service (`src/main/resources/static`, no dependencies or build step) and works on phones.

| Tab | What |
|---|---|
| Overview | *Needs you* (homework without contents, tasks that are behind), study time, active days, answered questions (points and money only if points are on), **questions per homework** (how many and how many % right, practice and mock test, filter on one homework, and what's *hard right now*), today's plan, upcoming homework and tests, latest sessions and exercises |
| Homework & tests | Add, paste text (e.g. from InfoMentor), upload a file (new homework or material for an existing one), fill in what's included, plan, mark as done, delete |
| Plan | Three weeks ahead; days without tasks are merged. Drag ⠿ to move tasks between days or reorder (⋯ on phones); minutes against the daily max are shown |
| *The student's name* | Coach (name, tone, wishes, points on/off) · Planning (max per day, study days, study time) · Voice · Calendar (the school's calendar in, and the plan out to Google) · Points (if on) |
| System | Students and codes · Claude and cost · Log · Connection (password, log out) · Backups · Tab5 (connection status, software) |

### Several families

One Pluggis server can be shared by several families, each with its own login, students, settings and keys.

- **Sign-up:** a new family chooses *Create an account for a new family* on the login page (email, password, family
  name and the student's first name). If the server can send email, they first confirm their address via a link.
- **You approve:** the family can't log in until you (the person running the server) approve it under
  **System → Families**. You get an email when someone is waiting. There you can also disable or delete a family
  (deleting removes its students, homework, plans and everything else).
- **Own keys:** each family enters its **own Claude API key** (and Azure key if they want those voices) under
  **System → Family and keys**. Their Claude calls never use your key or your Claude Code subscription. Without a key
  Pluggis tells them to add one. They buy credits in the Anthropic Console and pay per use – roughly $6 (60 SEK) a
  month per student with normal use ($2.5–15 depending on how much). The admin guide has a cost table. Keys are stored encrypted (AES-GCM; set `PLUGGIS_SECRET_KEY` to keep the master key
  outside the database). Only the end of a key is ever shown again.
- **Own settings:** voice, speed, plan settings, points, calendar and the cost overview are per family (and student).
  Your Google Calendar connection, backups, the log, email settings and the Claude mode are only shown to you.
- **Separate data:** a parent only sees and reaches their own family's students and devices; this is covered by a
  test that tries to read another family's homework, devices and owner pages.
- **More parents:** a parent can invite the other parent by email (System → Family and keys).
- **Email (optional):** set SMTP and the server's public address under **System → Server and email** (e.g. Gmail with
  an app password, and the Tailscale Funnel address). Links in the emails only ever use that address.
- **Your login:** you keep your password; your email is `PLUGGIS_ADMIN_EMAIL` (or `admin` if not set) and can be
  changed. The login page also accepts just your password with the email left empty.

### Several students

Each student has their own homework, plan, material, flashcards, calendar, name, tone, language and points.

- **System → Students:** add a student, change the code or delete.
- Choose which student you're looking at in the **student picker** top left in the parent view.
- Each student gets a **fixed 10-character code** (e.g. `K7M2Q 8HXR4`, shown in two groups; no easily confused characters like 0/O and 1/I). Older 5-character codes keep working until *New code* is pressed.
  The code is the student's login in the phone chat and on the Tab5. *New code* makes the old one invalid.
- Guessing protection: at most 20 wrong attempts per 10 minutes and address.
- Existing data from before multi-student support belongs to the first student.
- Technically: Hibernate `@TenantId` (the `student_key` column) filters homework, plan, material and flashcards
  per student; sessions, points and conversations belong to the student's device id (assigned automatically).

### Light and dark

The student chat and the parent view follow the phone's or computer's setting. The **◐** button top right switches
between *follow the device* (◐), *light* (☀) and *dark* (☾); the choice is saved in the browser. The Tab5 is always in
Pluggis blue.

### Student chat on the phone

The student chat (`/`, or `/chat.html`) is a separate, mobile-friendly page for the student (built for iPhone): chat
with Pluggis (text or 🎤), quick buttons to start studying/quiz/finish, see today's plan and tick it off, see the
homework and upload material (photo, screenshot, Word, PowerPoint, PDF), practise (the **Öva** tab: flashcards, quick quiz,
fill in the gap, Explain to Pluggis, mock test, match pairs, right order, and the vocabulary quiz on language
homework – gives points), and see the points.

- The student opens `/elev` (or the start page `/`) and enters their code – or gets the link with the code (`/elev#k=CODE`) via *Copy link* /
  *Share* under System → Students. Open in Safari → Share → *Add to Home Screen*.
- With the code the student only reaches their own things: chat, plan, homework, upload, decks (practise, not edit)
  and points – not settings, point bonuses, payouts, calendar, logs or siblings' data.
- Tap the Pluggis name in the chat to log out (e.g. on a shared phone).
- **From the plan:** reading tasks ("Läs s. 182–187" – read p. 182–187) have a **🎧 Listen** button that opens the
  homework and reads exactly those pages aloud. Reading stops after the last page and the task is ticked off.
  Practice tasks ("Övningspass: …" – practice session) have **▶ Start**: a timer runs for the task's minutes at the
  top of the screen while the exercises take turns (quick quiz, match pairs, fill in the gap, right order, and Explain
  or the vocabulary quiz on language homework). *Nästa övning ›* skips to the next one. When the time is up the task
  is ticked off (+3 points); ✕ ends early without ticking off. "Testprov i Pluggis" starts the mock test on its own.
  If the pages of a reading task aren't in the uploaded material, reading starts from the beginning.
- **Listen to the material:** at the top of a homework/test there is a player that reads all uploaded material
  page by page (▶/⏸, ⏮ previous sentence, ⏭ next page, progress bar). Where the student is is saved on the homework
  so that they can continue later – also on another device – and pages that have been listened to get ✓.
  *🎧 Listen from here* on each page jumps there. The time counts as practice. Reading stops if the phone is locked
  (the browser pauses the page).
- **Questions from the book:** when the material has the book's own questions ("Test yourself", review questions),
  Pluggis picks them out. Mock tests and quizzes take about a third of their questions from them – teachers often
  build tests on them – and a separate *📖 Questions from the book* exercise (only shown when there are any) lets the
  student answer them in their own words, graded by Pluggis.
- **Listen with questions:** the second button, *❓ Listen with questions* (*With questions* on the Tab5), pauses after
  each page – and roughly every 300 words on long pages – for two short multiple-choice questions about what was just
  heard (1–3 per pause, chosen in the parent view, default 2). Claude makes the questions for up to 12 sections in one
  go when listening starts. A wrong answer shows the right one; *Skip the questions* continues (the parent can turn
  skipping off). Wrong answers are saved with the homework and come back in
  "Hard right now", so they are practised until they stick.

### The student and the coach's tone

Under **the student's tab → Coach**: the student's name, the coach's tone (calm, direct, playful, like an older
friend or like a sports coach) and your own wishes. They are added after the coach's fixed rules – the coach still
doesn't give ready-made answers.

Statistics are also available as JSON: `GET /api/devices/{id}/stats?days=14`.

## Homework in, planning and reminders

**Any calendar subscription works** – anything that gives an iCal link (`webcal://`, `webcals://` or `https://…ics`),
e.g. InfoMentor (`webcals://im2-api.infomentor.se/…`, what Pluggis was built with), Google Classroom, Microsoft
Teams/Outlook, Schoolsoft, Unikum or Vklass. Pluggis keeps only what looks like homework and tests (unless you choose
everything). Under **the student's tab → Calendar** (or the shortcut **Homework & tests → 📅 Calendar**) paste the link, choose
"only homework and tests" and press **Save and sync**. It is then synced every hour; changed dates give a new plan.
The link is personal – treat it like a password (it is only stored in Pluggis' database).

Other ways in:

1. **.ics file:** same tab → *Choose .ics file*, preview and choose which events to include.
2. **Screenshot of the weekly plan:** *📷 Take a photo or upload homework* in the student chat.
3. **Paste text** from the weekly plan/weekly letter: `POST /api/homework/text` with `{"text":"..."}`.
4. **Upload a file** (image, Word .docx, PDF, .txt): *📎 Upload file* and choose **New homework or test**
   or an existing homework. Attached to a homework the file becomes *material*: Claude reads what's included
   (sections, pages, concepts), the homework is updated, the plan is redone and – if you tick the box – it becomes
   flashcards. `POST /api/homework/upload` (field `file`, repeated for several files – at most 10; optional
   `homeworkId`, `flashcards=true`). Several pages are read by Claude together; photos are scaled down in the
   browser before they're sent. Word text is read locally and saved even if Claude doesn't respond. Old .doc isn't
   supported – save as .docx.

**Page numbers in the book:** when Claude reads a photo of a book page it also reads the printed page number (a
spread becomes e.g. 182–183). That's how "Läs s. 182–187" in the plan finds the right page, and how planning knows
how long the pages take. Under **Material** on a homework in the parent view there is **🔢 Read page numbers** for
photos uploaded before this existed (Claude only sees the saved images), and the pages of each part can be corrected
or filled in by hand. Pages without a page number are flagged in the parent view (overview, homework list and the
Material tab), since "Läs s. 40–45" can't find them.
**Several pages in a row:** in the parent view, *📷 Fota sida* opens the camera directly and *📷 Ta en till* (take
another) after each photo – one tap per page – then *Skicka* sends them all to Claude together. `POST /api/homework/{id}/material/pages` (`?overwrite=true` reads all again) and
`PUT /api/homework/material/{id}/pages` with `{"bookPage":182,"bookPageTo":183}`.

The calendar usually only gives a title and a date – if the contents are missing the coach asks what's included.
From screenshots and text Claude extracts the homework/test, the date and the contents.

**Planning:** when the contents are there (`set_homework_content` via the coach, or
`POST /api/plan/homework/{id}/content`) Claude makes a plan with tasks of 15–25 minutes on the study days up
to the date. **No contents, no plan:** homework or a test without "what's included", steps or uploaded material
isn't planned (old tasks are removed, and *Replan everything* shows it as skipped) – it is included once contents or
material are added.
**Reading time from the material:** Claude gets the reading time of each book page (about 140 words/min) and chooses
a suitable number of pages per reading task. The minutes of reading tasks are then recalculated from the pages (with
a margin, at least 15 and at most 30 min). Pages are always written as "s. 40–45" and exercises as
"Övningspass: <what>" (a mixed practice session, 10–20 min), so that they can be started in the app and on the Tab5.
**When studying for a test starts** is worked out in code, not by Claude: the minutes the test needs (reading time
from the material, about half of that for practice, and the mock test – times the weight) give a number of study
days at about 25 min per day plus a buffer day, and the plan starts that many study days before – never earlier than
the higher number and never later than the lower one ("start 2–4 days before"). The limits per test size are set
under **the student's tab → Plan och tider** (defaults: small quiz 2–4 days before, normal test 4–10, big test 7–11). Homework that's handed in
keeps all days up to its date.

Before a test the time goes mostly to reading/listening, practice sessions and mock tests: exercise-book tasks are
at most about a fifth of the time and none the last two days (except maths and other tests where solving problems
is the practice), and bigger tests (at least 5 study days, weight 70 % or more) get two mock tests – one halfway and
one 1–2 days before. Plans made before this change keep their old wording ("Gör ett snabbquiz …") until they're redone; ▶ Start still
gives a practice session. Before a test, new material is finished 1–2 days before and the
last days are repetition and flashcards. Ticked-off tasks give points and are kept when replanning.
**Max minutes per day and study days** are set per student under **Plan och tider** (the max applies to all studying
that day, all homework and tests together). Tick *Gör om planerna* (redo the plans) to replan everything.
**Every study day is filled up to the max:** what the plans don't use is filled with *Övningspass* (practice session)
and *Lyssna och repetera* (listen and repeat) for the test or homework that is nearest in time and whose plan covers
that day. The filling is redone whenever a plan changes and every night, so it gives way when real tasks come in.
**When time is short before a test** – fewer study days left than the test should have had (put off, or added late),
or more left to do than fits under the max – the last 3 days before the test go up to *Vid ont om tid inför prov*
(default 120 min, can be turned off). The log line `Läxa 8: behöver ca … min till provet …` shows the calculation.
Default for new students: `PLUGGIS_MAX_MINUTES_PER_DAY` (40) and `PLUGGIS_STUDY_DAYS`.
**Weight** (10–100 %, default 50 %) is set per homework/test in admin. Higher weight gives more time, more
repetitions and an earlier start in the plan, lower weight keeps it short. The daily max always applies; a changed
weight redoes the plan.

**Adapted for dyslexia:** the questions in all exercises are read aloud automatically when they're shown (in the app
and on the Tab5, unless the voice is off under 🔊), all material can be listened to, answers can be spoken instead of
written, and the coach and the exercises use ordinary, short words without abbreviations.

**Built with ADHD in mind (and useful for everyone):**
- **One block per subject every day:** tasks are grouped per homework/test (nearest deadline first, then weight) so
  that the student doesn't jump between subjects. Each subject has a fixed colour and symbol (🧪 science, ➗ maths,
  📖 Swedish, 🇬🇧 English, 🗣️ languages, 🌍 social studies …) in the chat, admin and the calendar. Days you have
  ordered by hand keep your order.
- **Proper sessions:** every task is at least 15 minutes (at most 25), and no "just read the headings" tasks.
  Reading tasks are only reading ("Läs s. 40–45", can also be listened to in Pluggis) – the active part happens in
  separate tasks with the exercises in Pluggis, not as writing assignments. The day's most concrete task comes first
  so that it's easy to get started.
- Never two reading tasks in a row; repetition first with the book open, then without (like in the test).
- **The time you set is used:** every study day is filled up to the daily max, and up to 2 hours the last days
  before a test when the student is behind.
- **Every night** (03:30) what's behind is replanned, within the daily max – instead of piling up on the next day.
- **Whole day done** gives a +5 bonus, and the chat shows a countdown and "% done" per test/homework (the coach
  mentions it too).
- **Study time and an if-then plan** per student (Planning), e.g. "16:15, after the snack".

**Reminders:** at the student's study time (default 16:30) the chat says what's first on today's plan and what's due
tomorrow, and two hours later comes a gentle nudge if no session has been started. Only on study days.

## Google Calendar

The plan can be put in a Google Calendar: **one session per day** at the student's study time, as long as the day's
tasks, with the tasks (☐/✅) in the description and a notification when it's time. Ticked-off tasks show up after
about 15 seconds, and every night the window (3 weeks) rolls forward. Pluggis only touches its own sessions.

Pluggis uses a **service account** and talks to Google itself – nothing needs to be opened to the internet.

1. [console.cloud.google.com](https://console.cloud.google.com): create a project (e.g. *pluggis*).
2. *APIs & Services → Library*: enable the **Google Calendar API**.
3. *IAM & Admin → Service Accounts → Create*: name *pluggis*, no roles needed. Open the account →
   *Keys → Add key → JSON*. Save the file as `secrets/google-sa.json` next to `docker-compose.yml`.
4. `docker compose up -d` – the log says "Google Kalender påslagen (tjänstekonto …)" (Google Calendar on).
5. In Google Calendar: preferably create a separate calendar (*Pluggis – Fred*), open its settings →
   *Share with specific people* → add the service account's address with **Make changes to events**.
   Copy the **Calendar ID** under *Integrate calendar*.
6. Pluggis → the student's tab → **Calendar** → paste the calendar ID → *Connect and sync*.
   Share the calendar with the student and the sessions show up on the student's phone.

The calendar ID is connected per student. *Disconnect* removes upcoming sessions from the calendar.

## Flashcards and exercises

**Decks aren't kept:** every exercise is made new from the homework's material. Generated decks are temporary and
are removed automatically when they're older than 6 hours (when the student starts a new exercise). So admin no
longer has a Practise tab.

- **Quick quiz and fill in the gap:** Claude makes questions from the homework's contents and material – multiple
  choice with four options or a sentence with a gap (`___`) to fill in. The student does them from the **Öva** tab or
  the homework's page in the chat, the parent with *⚡ Make quiz* in admin, and the coach with `create_quiz`. They are
  decks like all others (same repetition and points); in the voice quiz the coach reads the options A–D aloud. The
  prompt is in `prompts/quiz.md`.
- **Explain to Pluggis:** the student gets a concept from their material ("How can plants eat light?") and explains
  it in their own words – written or with the keyboard's microphone. Pluggis plays a curious younger friend and asks
  at most two follow-up questions about what's missing, and then shows which key points were covered (✓) and what can
  be added (○). +5 points for explaining (once per concept and day). Under **Öva** and on the homework's page.
  The prompt is in `prompts/explain.md`.
- **Mock test:** a practice test that resembles the real one – about 10 questions over everything that's included
  (multiple choice, fill in the gap and 2–3 written questions), one question at a time, hand in and get the result.
  Multiple choice and gaps are marked directly, written questions by Claude (0–2 points, generously). The result page
  starts with **"Det här blev fel"** (what went wrong): each missed question with your answer and the right answer (or
  a good answer for written questions) – in the app and on the Tab5. All questions are under *Visa alla frågor*, and
  the missed ones become a deck "🔁 Repeat: …". +10 points for doing the test. The plan adds "Testprov i Pluggis"
  1–2 days before the test (and one halfway for bigger tests), with a 📝 Start button in the chat. The prompt is in
  `prompts/exam.md`.
- **Reading the options aloud** can be turned off per student under **Eleven → Röst → Uppläsning**: then only
  the question is read aloud in quick quizzes and mock tests, the options stay on the screen. The gap in
  fill-in-the-gap questions is read as a short pause.
- **Number of questions:** the parent sets the default for practice (quick quiz, fill in the gap, vocabulary quiz)
  and for the mock test under **Eleven → Planering** – 10, 15 or 20. The student can pick 10, 15 or 20 just that
  time (a row of chips in the app, a button on the Tab5). In the mock test you can go back a question (*‹ Förra*)
  and change the answer, in the app and on the Tab5.
- **Hard right now:** a question counts as hard when it has been answered wrong in the last four weeks and hasn't been
  right the last two times. New quick quizzes, fill-in-the-gap, vocabulary quizzes and mock tests for that homework
  include it (reworded, about a third of the questions) until it sits – right twice in a row. The overview shows the
  list per homework.
- **🧩 Match pairs:** concept and explanation (or word and translation) from the homework's decks – tap one and then
  what belongs with it. Time and record per homework (saved on the phone). Played entirely in the app, without Claude.
- **🔢 Right order:** Claude makes 2–3 sequences from the material (process steps, events, chains); the student taps
  the steps in the right order and then gets a sentence about why. The prompt is in `prompts/order.md`.
- Both give +3 points (once per exercise and day).
- **Vocabulary quiz (app and Tab5):** on language homework, Claude picks out the words from the material
  (`prompts/vocab.md`), Pluggis says the word and the student answers – aloud on the Tab5, aloud or typed in the app –
  in Swedish or in the language being learned. Any of the answers counts ("hunden / en hund"), with or without an
  article.
- **Practise a sub-topic:** when the homework is selected, *Öva på: Allt · Siffror 1–100 · Veckodagar …* (practise:
  everything · numbers 1–100 · weekdays) is shown. The sub-topics are found when the material is read (older homework
  the first time, `GET /api/homework/{id}/topics`, prompt `prompts/topics.md`) and the choice applies to all the
  exercises – also on the Tab5.
- **Time in Öva counts as studying:** the app measures active time (only while it's visible and the student has
  tapped or typed in the last two minutes) and the server never counts more than the time that has actually passed.
  From 1 minute it's saved as a session – study minutes in the statistics, minute points (from 3 min) and streak, but
  no "kept the whole session" bonus. If a regular session is running the time is already counted there. If there's a
  task in today's plan for the same homework, the app asks afterwards whether it should be ticked off.

- The coach creates decks with `create_flashcards` (from a topic or the student's own material),
  or the student photographs vocabulary/notes (long press on the red button).
- Quizzing happens by voice: the coach reads the front (which is also shown on the screen), the student answers,
  the coach marks generously and the card is flipped on the screen.
- **Leitner repetition** in five boxes: right → next box (10 min, 1, 3, 7, 21 days),
  wrong → box 1 and back in 2 minutes. The prompt is in `prompts/flashcards.md`.

## Points and pocket money

The basic idea is to **reward effort more than right answers** – it's the habit of sitting down that should be built.

| What | Points |
|---|---|
| Attempt on a card | 1 (+2 if right), at most 2 times per card and day |
| Minute in a session | 1 per minute, only real time, at most the planned time, at least 3 min |
| Kept the whole session | +5 |
| Homework done | +10 |
| Task in the plan ticked off | +3 |
| Streak (days in a row with a session) | 3 × number of days (max 7) |
| Bonus from a parent | optional |

- **On/off per student:** the student's tab → Coach → *Use points*. Off hides the points button and the Points tab
  in the student chat and point notices in the chat, and the coach doesn't mention points or money. Points are still
  counted in the background.
- Points are **never** deducted.
- Kronor: `PLUGGIS_SEK_PER_POINT` (default 0.10 = 10 points/krona) with the cap `PLUGGIS_WEEKLY_CAP_SEK`
  (default 50 SEK/week). Set `PLUGGIS_REWARDS_ENABLED=false` if the coach shouldn't talk about money.
- The rules are in `RewardRules` and are easy to change.
- Money as a reward can, over time, crowd out the student's own motivation. Consider tapering off the money part once
  the habit is there, and keep the points and streaks.

## Weekly report

**The student's tab → Weekly report** (also *📄 Weekly report* on the Overview): the last seven days – time studied
and per day, days with studying, how much of the plan was done and what wasn't, how many questions were right,
points and pocket money – plus **hard right now** (questions and words that were wrong more often than right) and
**next week** (tests and homework, planned time). ‹ Previous goes back a week at a time, 🖨 Print gives a clean page.
`GET /api/report/week?weeksAgo=0`. "Hard right now" counts from when this was added (the card text is now kept
with each answer, since practice decks are removed after a few hours).

## Backups

**System → Backups** in the parent view: the whole database (homework, plans, material, points, students, settings)
is copied every night at 03:15 (can be turned off) and with **Back up now**, while Pluggis is running (H2
`BACKUP TO`). The 14 latest are kept in `data/backups` in the Docker volume (`PLUGGIS_BACKUP_KEEP` to change) and
can be downloaded or deleted there. Download one now and then and keep it somewhere else – the volume is on the
same disk. Restoring: stop Pluggis, unzip the file into the data folder (it replaces `pluggis.mv.db`) and start
again; the commands are shown in the panel. With Postgres, use `pg_dump` instead.

## Cost

The **Cost** tab in admin shows what Claude costs: this month, today, bars for the last 30 days, per function (coach,
planning, photos, flashcards …) and per student. Every call is saved per day with tokens and cost according to the
API price list (`pluggis.costs` in `application.yml`, exchange rate with `PLUGGIS_USD_SEK`, default 10 SEK/USD). Calls
that went via the subscription (Claude Code) cost nothing extra and are shown separately as "saved". The tab also
shows how much of Azure's 500,000 free characters per month has been used. The figures are an estimate – the exact
invoice is in the Claude Console.

## Thanks

The coach's ADHD-friendly way of answering is based on the rules in the Claude skill
[i-have-adhd](https://github.com/ayghri/i-have-adhd) (MIT), rewritten for a Swedish voice coach in
`src/main/resources/prompts/coach-system.md`.

## The desk screen (M5Stack Tab5)

A Tab5 on the desk talks to the server like the student chat and only reaches the student's own data (it logs in
with the student's code). Firmware in [firmware/tab5](firmware/tab5), the interface drawn with LVGL 9 in the logo's
colours and the Atkinson Hyperlegible typeface (built to be easy to read).

- **Öva** (Practise) – homework and tests on the left, the six exercises on the right (quick quiz, fill in the gap,
  Explain/vocabulary quiz, mock test, match pairs, right order), *Öva på:* sub-topics. Questions are read aloud;
  answers can be spoken.
- **Chat** – the coach: the reply on the screen and in the speaker, *Håll in och prata* (hold and talk), a session timer.
- **Läxor** (Homework) – all material is read aloud page by page, and where you are is saved (also in the app).
- **Plan** – one day at a time; tick off, 🎧 listen to reading tasks, ▶ start a practice session (a timer with
  exercises that take turns), ⏱ focus timer on ordinary tasks.
- **Focus timer** (15/25/45 min or the task's time), **clock on the charger** with the next test and what's left
  today, volume, battery, and WiFi, server, student code, shutdown time, brightness, software updates and
  **Stäng av** (turn off) under ⚙.
- **Turning it off:** *Stäng av* under ⚙, or double-press the power button on the side (one press turns it on).
  A single press while it's on is a reset, not a shutdown.

The images are drawn with the simulator (`firmware/tab5/sim/run.sh`, test data):

<table>
  <tr>
    <td align="center"><img src="docs/screenshots/tab5/start.png" width="300" alt="Start screen"><br><sub>Start screen</sub></td>
    <td align="center"><img src="docs/screenshots/tab5/ova.png" width="300" alt="Practise: homework and six exercises"><br><sub>Practise: homework and six exercises</sub></td>
    <td align="center"><img src="docs/screenshots/tab5/snabbquiz-svar.png" width="300" alt="Quick quiz"><br><sub>Quick quiz</sub></td>
  </tr>
  <tr>
    <td align="center"><img src="docs/screenshots/tab5/glosforhor.png" width="300" alt="Vocabulary quiz (answer by voice)"><br><sub>Vocabulary quiz (answer by voice)</sub></td>
    <td align="center"><img src="docs/screenshots/tab5/forklara.png" width="300" alt="Explain to Pluggis"><br><sub>Explain to Pluggis</sub></td>
    <td align="center"><img src="docs/screenshots/tab5/testprov.png" width="300" alt="Mock test"><br><sub>Mock test</sub></td>
  </tr>
  <tr>
    <td align="center"><img src="docs/screenshots/tab5/matcha.png" width="300" alt="Match pairs"><br><sub>Match pairs</sub></td>
    <td align="center"><img src="docs/screenshots/tab5/ordning.png" width="300" alt="Right order"><br><sub>Right order</sub></td>
    <td align="center"><img src="docs/screenshots/tab5/lyssna.png" width="300" alt="Listen to the homework page by page"><br><sub>Listen to the homework page by page</sub></td>
  </tr>
  <tr>
    <td align="center"><img src="docs/screenshots/tab5/plan.png" width="300" alt="Plan with Listen with questions, Without questions and Start"><br><sub>Plan with Listen with questions, Without questions and Start</sub></td>
    <td align="center"><img src="docs/screenshots/tab5/chat.png" width="300" alt="Chat with the coach"><br><sub>Chat with the coach</sub></td>
    <td align="center"><img src="docs/screenshots/tab5/fokustimer.png" width="300" alt="Focus timer"><br><sub>Focus timer</sub></td>
  </tr>
  <tr>
    <td align="center"><img src="docs/screenshots/tab5/klocka.png" width="300" alt="The clock on the charger"><br><sub>The clock on the charger</sub></td>
    <td align="center"><img src="docs/screenshots/tab5/wifi.png" width="300" alt="Choose WiFi on the screen"><br><sub>Choose WiFi on the screen</sub></td>
    <td align="center"><img src="docs/screenshots/tab5/installningar.png" width="300" alt="Settings"><br><sub>Settings</sub></td>
  </tr>
</table>

### Supported hardware

Only the **[M5Stack Tab5](https://docs.m5stack.com/en/core/Tab5)** (ESP32-P4), with or without a battery – made by [M5Stack](https://m5stack.com), see their docs for the full specs:

| Model | What |
|---|---|
| [Tab5 Kit (K145)](https://docs.m5stack.com/en/products/sku/K145) | With a removable NP-F550 battery – recommended, can sit on the desk without a cable |
| [Tab5 (C145)](https://docs.m5stack.com/en/products/sku/C145) | Without a battery – powered via USB-C (or a battery bought separately) |

| Part of the Tab5 | Used by Pluggis |
|---|---|
| ESP32-P4 (two RISC-V cores), 16 MB flash, 32 MB PSRAM | ✅ firmware and screen buffers (in PSRAM) |
| 5" IPS screen 1280×720 with touch (GT911, or ST7123/ST7121 on newer units) | ✅ via M5Unified/M5GFX |
| ESP32-C6 for WiFi (2.4 GHz) | ✅ 2.4 GHz networks only |
| Two microphones (ES7210) | ✅ *hold and talk* / answer by voice (speech is recognised locally on the server) |
| 1 W speaker (ES8388 + NS4150B) | ✅ the coach's voice, read-aloud, sounds for right/wrong |
| Battery and charging (INA226) | ✅ battery level, charging, shutdown, the clock mode on the charger |
| 2 MP camera (SC2356), real-time clock (RX8130CE, time is taken from the network), microSD, USB-A, RS485, Grove/M5-Bus, motion sensor (BMI270), headphone jack | – not used (homework is photographed with the phone) |

Other ESP32 screens (Core2, CoreS3, Cardputer etc.) aren't supported: the interface is built for the Tab5's 1280×720.

### Getting started with the Tab5

- Copy `include/config.example.h` to `include/config.h` and fill in the server's **IP address** and **the student's
  code** (`PLUGGIS_CODE`, the same as in the student chat). WiFi, server and code can also be chosen on the screen
  under ⚙ – it's saved in the Tab5 and takes precedence over `config.h`.
- Flash with PlatformIO: connect USB-C, hold reset for ~2 s until the green light blinks quickly, `pio run -t upload`.
- **Troubleshooting:** tap the WiFi icon or *Ansluter* (connecting) for WiFi, IP, server, the chat, the latest error
  and memory. The server logs refused screens (`docker compose logs pluggis | grep -i enhet`).

### Updating the Tab5 over WiFi

After one USB flash with this firmware, the Tab5 is updated without a cable:

1. Every push to `main` that touches `firmware/` builds `firmware.bin` in GitHub Actions and puts it, with
   `version.txt`, in the GitHub Release **`tab5`**. The version is the date and commit, e.g. `2026.11.27.1430-ab12cd3`.
2. On the Tab5: **⚙ → Check for update** (*Leta efter uppdatering*). The Pluggis server fetches the release from
   GitHub (it's the server that talks to the internet, not the Tab5) and the Tab5 compares the versions.
3. **Update now** (*Uppdatera nu*): the Tab5 downloads the file from the server, checks the MD5, writes it to the free
   app partition and restarts. Not while the focus timer runs, and not on battery below 30 %.
4. After the restart the new version must reach the server within two minutes (with WiFi up). Otherwise the Tab5
   switches back to the previous version and says so.

- **Your settings are kept:** WiFi, server, student code and the rest are stored in the Tab5 (NVS), which an update
  doesn't touch. Values that only existed in `config.h` are copied there on the first boot of this firmware, so the
  CI build (made without `config.h`) uses them too.
- **Parent view → System → Tab5:** shows the version on the server, *Check for a new version*, and *Upload* for a
  `firmware.bin` you built yourself.
- A private repo needs `PLUGGIS_GITHUB_TOKEN` (read access) in `.env`. Other repo: `PLUGGIS_FIRMWARE_REPO`.
- The automatic switch-back covers a firmware that starts but can't reach the server. A firmware that crashes before
  it gets that far needs a USB flash.

More in [firmware/tab5/README.md](firmware/tab5/README.md).

## Security and privacy

This handles a minor's voice, images and schoolwork.

- **The parent view logs in with a password.** It's set with `PLUGGIS_ADMIN_PASSWORD` in `.env` when the server
  starts (at least 8 characters) and is stored as a PBKDF2 hash; the line can then be removed. The login is a signed
  cookie (HttpOnly, SameSite=Strict) valid for 30 days. Under **System → Connection** you can change the password, log
  out or *Log out everywhere*. At most 10 wrong attempts per 10 minutes and address. Forgot the password: write a new
  one in `.env` and restart.
- **The student chat and the Tab5 use the student's code** and only reach that student's data. There is no shared
  token: without a login or a student code everything is closed.
- The student code (10 characters): at most 20 wrong attempts per 10 minutes and address and at most 100 in total
  from all addresses – the same lock for the app and the Tab5. Change the code under Students if it has leaked.
- Metrics (`/actuator/prometheus`) are only on port 9091, which docker-compose only opens to the local machine.
- **Best: reach Pluggis via Tailscale** (or another VPN) instead of opening a port to the internet – then only your
  own devices can reach it at all.
- **If it does have to be on the internet:** only behind https (e.g. Caddy or Tailscale Funnel), never port 8080
  directly, otherwise the password and the student code travel in clear text. The Tab5 speaks https too (type
  `https://…` as the server address), see [Tailscale Funnel](docs/configuration.md#7-reach-pluggis-outside-home--tailscale-funnel-optional).
  On the local network the Tab5 uses plain http. Set `PLUGGIS_FORWARD_HEADERS=native`
  and make sure 8080 can't be reached past the proxy (e.g. `127.0.0.1:8080:8080` in docker-compose).
- The student's content isn't logged at INFO level. Keep it that way.
- Material on a homework is saved: the text (from Word/text, or as Claude read the image/PDF) and a scaled-down page
  image for photos, so that the student can look at the page again and have it read aloud. It's removed with the
  homework or the student. Images uploaded to create *new* homework aren't saved.
- Talk with the student about what is saved and what a parent can see.

## Next steps

1. An MCP server so that the same homework list can be reached from the Claude app and the home agent.
