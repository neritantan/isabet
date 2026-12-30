# Android UI (the modern app, "İsabet")

This is the design spec for the modern app (flavor `modern`,
[notes/android-two-apps.md](notes/android-two-apps.md)). The design's
screens are rendered in the gallery (`GalleryActivity`, debug builds).

## Where the app differs from the spec

These decisions come before the spec below.

- **The app never invents state.**
  - How far the bottle is in front of the eye is not known. So nothing says that the bottle is in the right place: no "Hizada", no check, no badge, nothing green on the eye. When no aim rule trips, the screen's edges glow green and the message is "Damlatabilirsin" ("Squeeze one drop"). It is only written, not spoken.
  - The glow and that text show only when all of these hold (`AimLook.ALIGNED`):
    - the state is AIMING;
    - the face, the eye and the mm scale are valid;
    - a tip reached the guidance in the last 100 ms;
    - no aim rule trips;
    - no warning clip is playing.
  - No tip is not "not aligned". The screen then shows a neutral aim screen: the bottle in the dial, and the DAMLA button.
  - Timing (`core/ui/AimLook.kt`):
    - entering "aligned" and "not aligned" waits 350 ms;
    - "too close" shows at once;
    - leaving "aligned" waits until 250 ms have passed without one aligned frame, so that a hand trembling at the border does not switch the glow. It ends at once when a warning starts to speak or the tip is too close.
- **The result (5.7) is replaced** by a much simpler screen, because the eye is blurred after a drop (`AfterDropPage`): a large check, "Done", "Next: 21:00" and OK. The voice says "Well done. One drop, right eye." with what was counted. Nothing says that the drop went in: no model judges that yet.
  - Without a counted drop, or over another eye than the plan's (or one that is not known), there is no "Done": it asks "Mark this dose as done?". The two answers are equally large.
  - OK goes back to Today.
- **Cloud line.**
  - Saved: "Buluta kaydedildi".
  - Queued: "Telefonda saklandı, sonra gönderilecek" (a cloud with an up arrow; the spec has no icon for it).
  - Rejected: "Buluta kaydedilemedi".
  - No key: no line.
  - The line never shows before the cloud has answered.
- **Countdown and preparation drops** follow the state machine's own time: `eyeClosedElapsedMs`, the rules' `close_eye` and `calibrationProgress`.
- **Warning names** map to the alert ids in `shared/alerts/alerts.json` (`core/ui/Warnings.kt`). The texts are read from there and never copied.
- **The camera block** is a crop of the full preview.
  - It is centred.
  - In aiming and placement it moves up when the centre crop would cut off the bottle tip above the target eye, and the eye stays in (`core/ui/Crop.kt`).
  - The models still get every full frame.
- **Languages.**
  - The screen's own texts are in `res/values/strings.xml`. Turkish is the default; another language goes in `res/values-<lang>/`. English is in `res/values-en/`.
  - Sentences use `{name}` placeholders, so each language keeps its own word order.
  - The screen takes the session's language, so the screen and the voice always use the same one. It is `language` in `shared/rules/demo.json`: `en` for the demo, `tr` for Turkish again. The PC demo (`make demo`) reads the same file. The classic app keeps the language of `rules.json`, Turkish (`demoLanguage` in `GuidanceActivity`).
  - The English sounds are in `shared/audio/en/`, their voice and its licence in `SOURCE.md` there.
- **Where to move the bottle.**
  - TIP_NOT_OVER_EYE says it in words: "Move the bottle a little to the left.", "... to the right.", or "Raise the bottle." when the tip is below the eye. The text, the voice and the arrow agree (`TipMove` in `core/ui/AimVoice.kt`).
  - Left and right are the user's own. The camera's picture is not mirrored, so `dxMm > 0` means the bottle is on the user's left and has to go right.
  - The alert's id, its wait of 4 s and its place in `alerts.json` are unchanged. Only its clip changes, and the alert manager uses that clip's length.
  - The texts are in `shared/audio/<lang>/clips.json`, the sounds next to it. Turkish has none, so it keeps the one sentence of `alerts.json`.
- **The green glow** (`GlowView`) comes from the four edges of the phone's screen, over everything, and fades inwards over 72 dp. It takes 200 ms to come and to go, stays as it is in between, and lets every touch through. Its four gradients are made once; only the view's opacity changes. The background keeps its colour. The window reaches the screen's edges on Android 15 and later. There is no frame around the camera, neither green nor orange.
- **Sounds that are not alerts** (`CuePlayer`). They play on a stream of their own and never cut or delay an alert; an alert that starts ends them.
  - Two sentences around calibration (`CalibrationVoice`, texts in `clips.json`). At its first moment without an alert or a reason for one: "Look straight at the camera and keep still. This takes a few seconds."; if an alert cuts it, once more. As it ends: "Good. Now bring the bottle above your eye.", once. The head is still upright then, so TILT_HEAD_BACK comes 0.3 s later and cuts it, in the silence after "Good.": the rest is only heard when the head is already back and the bottle in view. An alert is never held back for a sentence.
  - The klink, as the glow begins: 1300 and 2000 Hz, 180 ms, soft at the start. Once per glow, never while a warning speaks, and not sooner than 3 s after the last one: a glow that begins earlier is silent (`GlowCue`). No vibration: it would shake the phone and its picture while the drop is awaited.
  - A drop the camera found: the ding (660 and 880 Hz), a short vibration, a large check and "Drop detected", until "Close your eye gently" starts 1 s later. The words are not spoken: with the ding they take longer than that second. A press of the button alone shows no check.
- **Vision mode**, to show an audience what the app sees (`VisionView`, `core/ui/Vision.kt`).
  - A double tap on the camera's top left corner (120 dp, nothing shows it) opens it, another one closes it. It stays open from one session to the next.
  - Only the camera remains, larger and uncropped. Arrow, glow, texts and the button are hidden; the session, the voice and the klink go on. The result covers it.
  - It marks the face (points, corners, and MediaPipe's lines for outline, eyebrows and lips), both eyes with `1 - eyeBlink`, the bottle (a box with thick corners), the tip (a small box, the model's own but at least 14 dp), and for 2 s a drop the CAMERA found, at the tip's place when the drop was let go. Left and right are the user's own. The face has no confidence: it is not measured.
  - Top right: the tip in camera pixels, tip to eye in mm, whether the camera found a drop and how long after its release that was reported, camera frames per second.
  - Nothing older than 300 ms is drawn. At most 15 drawings a second, without new objects, the points in one call. The face and the bottle's box appear once, then nothing moves by itself.
  - Marks show as soon as a session runs, also while it still measures.
  - The classic app keeps its own overlay.
- **One line in the log at the end of each session** (tag `IsabetDrop`, vision mode or not): `drop finder: frames=… p95_ms=… skipped_tips=… working=… vision_mode=…`. The time is the finder's work per camera frame, counted as `GoneBenchActivity` does (`FinderLoad`). `working=false`: it failed in this session and was off.

## Around the session

`HomeActivity` opens the app: Today, the plan, My eye care. It has no camera and no models. Start opens `MainActivity`, which is one session, and comes back. English only: labels in `res/values/shell.xml`, sentences with a time or a number in `:core` (`core/plan/`, tested there), sentences that are also spoken in `shared/audio/en/clips.json`.

- **The plan stays on the phone.** One file in `noBackupFilesDir` (`PlanStore`), so it is in no backup and no copy to another phone. It is never sent, and no medicine name is ever logged. Without a plan, or with a file that cannot be read, the app opens with "Start" as it did before it had plans.
- **During a session nothing else runs**: the home screen stops its refresh, and no kept result is sent.
- **Today** (`Today`, `TodayPage`) is worked out from the phone's clock on every return to the app, at each new minute and when the clock or the time zone changes. Whole minutes, no seconds.
  - A dose is due from its time on. It is missed when the same medicine's next dose comes, or after 24 h when none does (the last day, chosen days).
  - Before its time: the wait, and "Start anyway", which first says when the next and the last drop are. A drop then counts as the next dose, if that one is today's (or less than an hour away). After the day's last dose a further drop counts for none: tomorrow's stays.
  - A drop makes the dose done only over the eye the plan names (`AfterSession`).
  - Both eyes are two doses, the right one first. Of several due doses the one whose time came last shows first.
  - Times are the phone's wall clock: 09:00 stays 09:00 in another time zone.
- **Two tabs** (`TabBar`) below the first screens: Today and My eye care, each an icon with its name. A question, a topic of My eye care and a session take the whole screen, without tabs. Their names grow with the system font up to 1.35 times, the pages fully.
- **The guide** (`GuidePage`): four cards, each a drawing and one sentence that is also spoken. It shows at the first start, before the plan: the last Next goes on to the plan's questions, Skip to the opening screen. Until one of the two it comes again. "How it works" in My eye care opens it later.
- **The plan's questions** (`PlanQuestions`, `QuestionPage`): one on each screen, said by the recorded voice as it is written; silent while TalkBack reads.
  - Skip takes what is shown, or leaves the answer out: no name, no eye (any eye then counts), every day, once a day, the suggested time, ongoing. If every question is skipped, nothing is saved.
  - Up to 8 times a day. Suggested times lie evenly between 09:00 and 21:00; hours and minutes (5 at a time) have their own − and +.
  - It is saved after the last question, before "Add another?".
  - A change is for the future: past days keep the plan they had, and the days of a length that is not changed go on counting. A removed medicine's name is erased from the file. Removing takes two steps, and the large button keeps it.
  - The keyboard is told not to learn the name.
- **My eye care** (`CarePages.kt`): four cards, and the whole card opens its topic on a screen of its own with a large Back.
  - Past drops come from `GET /v1/results` (`PastDrops`, `ResultSender.pastDrops`). The last list is kept on the phone and shows without a connection, with a line that says so. A field that is not known is not shown. They are the sessions, not the plan's doses.
  - This week, Monday to Sunday: every dose done is a full circle with a check, some of them half a circle, none an empty circle with a line through it. A day that is still open, to come or without a dose is an empty circle; the topic's screen says it in words.
  - No chart, no percent, no blame. A missed dose brings one sentence only: "Check the leaflet or ask your pharmacist."
- **Read to me** (`ReadAloud`), on top of My eye care, reads that screen with the phone's own speech. Only an English voice that is on the phone is used, so no text leaves it; without one there is no button. The engine is let go when the screen is left and before a session starts.
- **The reminder** (`Reminders` in `:core`, `DoseAlarm`): "Time for your eye drop" at a dose's time, once more 15 minutes later if it is still not done, then no more. The medicine is never named. A tap opens Today.
  - Only the next reminder is set, as one alarm of the phone; there is no service. It is worked out anew after a change of the plan, a dose that is done, a session, a restart, an update of the app and a change of the clock or the zone.
  - During a session none goes off. One whose time falls into it is left out; Today shows the dose afterwards.
  - The permission is asked for once a plan is saved. Without it the app works the same.
  - Exact alarms use `USE_EXACT_ALARM`, which Google Play allows for few kinds of apps: to be looked at again before a release in the store. Without it the reminder comes some minutes late.
  - Some phones (Xiaomi) start no app after a restart unless "Autostart" is on for it; then the reminder is back once the app is opened.
- **Pages** (`ui/Page.kt`) are one column that scrolls: with a large system font they grow, and nothing is cut. Every button is at least 64 dp high, with a TalkBack label. Nothing needs a long press or a swipe.

---

## The spec

For the agent implementing the Android UI in Kotlin. All sizes were designed on a 390 × 844 dp portrait screen, so 1 px in the design = 1 dp, and font px = sp. The Turkish UI strings must be used exactly as written here; the English ones are in `res/values-en/strings.xml`.

### 1. Rules that come before everything else

1. **Warning texts are fixed.** The voice clips are already recorded. Do not reword, shorten or re-punctuate them.
2. **State is never shown by color alone.** Every state also changes its shape, icon or text. The glow comes with its text and the klink.
3. **Nothing technical reaches the user.** No confidence values, FPS, model names, boxes, or raw keys such as `eye: right`. Keep them in logs, a debug build or vision mode, which no user meets by chance.
4. **No medical claims.** The result says "görünüyor" (it looks like), never that the drop certainly went in.
5. **Keep drawing cheap.** No blur, no shadows, no looping animation. No gradients, except the glow's, which are made once. Three models run at the same time.
6. **A thick border or solid navy fill means "you can press this".** White panels without a border are not buttons.

### 2. Colors

| Token | Hex | Use |
|---|---|---|
| `navy` | `#23295E` | All text, icons, borders, filled buttons |
| `lavender` | `#DDE3FB` | Default screen background |
| `mint` | `#CDEFDF` | Background when the camera found the drop or time is up; "Evet" card |
| `peach` | `#FCE6D2` | Background when the tip is too close; "Hayır" card |
| `white` | `#FFFFFF` | Panels, "Emin değilim" card, unfilled button |
| `highlight` | `#B9CFF7` | Icon fill, highlighted words in the result sentence |
| `glow` | `#14E07A` | The glow from the screen's edges |
| `mintRing` | `#8FD9B6` | Filled segments on the "time is up" ring, disc behind the found drop's check |
| `peachBright` | `#FFDDBC` | The large drop when too close |
| `dialBlue` | `#4450A8` | Dashed ring and center dot of the dial |
| `dialFill` | `#E4E8FB` | Inside of the dial ring |
| `dropBlue` | `#A9C8F3` | Drop in the button, not aligned and aligned |

Use a single light theme. Do not enable dynamic color or automatic dark mode.

Contrast, calculated with the WCAG formula:

| Pair | Colors | Ratio |
|---|---|---|
| Text on normal background | `#23295E` on `#DDE3FB` | 10.6:1 |
| Text on found drop / time up / yes background | `#23295E` on `#CDEFDF` | 11.0:1 |
| Text on too-close / no background | `#23295E` on `#FCE6D2` | 11.2:1 |
| Text on white panel | `#23295E` on `#FFFFFF` | 13.5:1 |
| Text on highlight | `#23295E` on `#B9CFF7` | 8.6:1 |
| Text on filled button | `#FFFFFF` on `#23295E` | 13.5:1 |
| Dial dashed ring | `#4450A8` on `#E4E8FB` | 5.8:1 |

### 3. Type

- **Atkinson Hyperlegible Next** (Google Fonts, designed for low-vision readers) for all text. Bundle the font files in the app; do not download at runtime.
- **Nunito ExtraBold (800)** for digits only. Atkinson draws zero with a slash, which could be misread in "10".

| Role | Size | Weight | Line height |
|---|---|---|---|
| Warning, up to 48 characters | 32 sp | 600 | 1.22 |
| Warning, over 48 characters | 28 sp | 600 | 1.22 |
| "Damla algılandı" | 58 sp, smaller until it fits one line | 700 | 1.0 |
| "Damlatabilirsin" | 32 sp, as a warning | 600 | 1.22 |
| "DAMLA" | 52 sp | 700 | 1.1 |
| "Başla" | 64 sp | 700 | 1.2 |
| "Yeniden başla" | 36 sp | 700 | 1.2 |
| App name on the opening screen | 68 sp | 800 | 1.0 |
| Opening sentence | 32 sp | 600 | 1.25 |
| Countdown digit (Nunito) | 170 sp | 800 | 0.95 |
| "saniye", "Ölçü alıyorum", "Sesimi dinle", "Tamamlandı" | 36 sp | 700 | 1.2 |
| Result sentence | 32 sp | 600 | 1.36 |
| "Damla göze girdi mi?" and the line under the answer | 27 sp | 600 | 1.25 |
| Answer: Evet / Hayır / Emin değilim | 72 / 60 / 43 sp | 700 | 1.05 |
| Doctor or pharmacist line | 25 sp | 700 | 1.25 |
| Cloud status | 25 sp | 600 | 1.2 |

**System font scale:** many older users set it high. On the camera and countdown screens, cap the scale at about 1.1 so warnings still fit. On the result screen respect the full scale and let the content scroll, with "Yeniden başla" pinned to the bottom.

### 4. Layout

Every guidance screen uses the same three blocks, so nothing moves around between steps:

| Block | Height | Notes |
|---|---|---|
| Top padding | 44 dp | Replace with status bar inset + 12 dp if that is larger |
| Message | 122 dp | Text left-aligned, vertically centered, 12 dp side padding |
| Gap | 14 dp | |
| Camera | 414 dp | Corner radius 36 dp. **This block flexes** (`weight(1f)`) |
| Gap | 14 dp | |
| Bottom block | 224 dp | Button or white panel, corner radius 48 dp |
| Bottom and side padding | 12 dp | Add the navigation bar inset at the bottom |

- On shorter screens the camera shrinks first. Below about 340 dp of camera height, reduce the bottom block to 184 dp.
- The camera preview is center-cropped and **mirrored**. Map model coordinates through the same crop and mirror before drawing.
- Keep the screen on for the whole session, and lock to portrait.
- The message is on top because it sits next to the front camera, where the user is already looking.

### 5. Screens

#### 5.1 Opening
Background `lavender`. Drop illustration 190 × 236 dp, "İsabet", then: "Damlanı birlikte damlatalım. Seni sesle yönlendireceğim." Filled navy button "Başla", 224 dp high, full width.

#### 5.2 Preparation (measuring, about 10–20 s)
- Message: "Başını dik tut ve kameraya düz bak."
- Camera overlay: solid face oval, white 7 dp stroke over navy 13 dp stroke.
- Bottom panel: five drops (46 × 58 dp, 14 dp gap) that fill one by one with real progress, and "Ölçü alıyorum" below.
- If the face is not positioned well, replace the message with the warning, make the oval dashed (26 on, 26 off) and show the warning's icon in the panel. Return to the drops when it is fixed, keeping the progress if the measurement is still valid.

#### 5.3 Head and bottle placement
Message + camera + white panel with the matching icon at 160 dp.

#### 5.4 Aiming (most important screen)
The whole bottom block is the DAMLA button.

| | Not aligned | Too close | Aligned |
|---|---|---|---|
| Background | `lavender` | `peach` | `lavender` |
| Message | Şişenin ucu gözünün tam üstünde değil. (English: where to move it) | Şişenin ucu gözüne çok yakın. Biraz uzaklaştır. | Damlatabilirsin |
| Screen's edges | – | – | Green glow |
| Arrow on camera | Toward the eye | Up | None |
| Button | White, 5 dp navy border | White, 5 dp navy border | White, 5 dp navy border |
| Dial in the button | Small drop outside the dashed ring + arrow | Very large drop covering the ring + up arrow | A plain drop, no ring |

A dashed ring (white dashes on navy) goes around the target eye. It only says which eye it is: it looks the same in all three states, and it is not in vision mode. The ring and the arrows have a navy underlay, which keeps them visible on any skin tone or light.

**Dial:** view box 320 × 168, drawn at 267 × 140 dp. Ring center (160, 84), radius 66.
- Compute `offset = tip − target` in mirrored preview coordinates, so the drop is on the same side as the bottle in the picture.
- Move the drop along `offset`, clamped so it stays inside the view box. The arrow points from the drop to the center.
- Round the arrow to 8 directions, so it does not shake with the hand.
- Smooth the position and redraw the dial about 10 times per second at most, independent of the camera frame rate.
- Change state only after the new state has held for a short moment (start with 300–400 ms and tune on a device). Without this, glow and text will flicker for a trembling hand.

**DAMLA button:**
- Always enabled in this step, in all three states. The user may already have released the drop.
- Register on touch-down, not on release: a trembling finger often slides.
- Ignore repeat touches for about 1 second, so one drop is not counted twice.
- Give a short vibration on press.
- If the face or eye is lost while aiming, **keep the button**: show that warning's icon in place of the dial, with DAMLA under it.

#### 5.5 Eye closed, countdown
- No camera image. Keep the camera running in the background if the models need it.
- Message: "Gözünü yavaşça kapat. Süre bitince haber vereceğim."
- Ring 366 dp: one arc per second. For 10 s: 10 arcs of 24° with 12° gaps, radius 158 dp, stroke 28 dp, round caps. Remaining seconds are solid navy; elapsed ones are white (18 dp) inside a navy outline. Redraw once per second, no sweep animation.
- Panel: closed-eye icon 112 dp + "Sesimi dinle".
- When squeezing is detected, swap the message and icon to "Gözünü sıkma, hafifçe kapalı tut."
- Take the duration from configuration. With many seconds, keep 10 arcs and let each stand for a tenth of the time.

#### 5.6 Time is up
Background `mint`. Message "Süre doldu. Gözünü açabilirsin.", full ring in `mintRing`, large check mark, open-eye icon + "Tamamlandı". Move to the result after the voice clip ends.

#### 5.7 Result
From top to bottom: calm face (184 × 140 dp) with the treated eye circled, the sentence, the answer card (radius 36 dp), cloud status (44 dp), "Yeniden başla" (104 dp, filled navy, radius 44 dp).

Sentence: "**Sağ** gözüne **1 damla** damlattın. Gözün **10 saniye** kapalı kaldı." Bold parts come from data, on a `highlight` background with 12 dp radius. Use "Sol" for the left eye and move the circle: the face is mirrored like the preview, so the **right eye is on the right side**.

| Answer | Line below | Card | Icon |
|---|---|---|---|
| Evet | Göze girmiş görünüyor. | `mint` | Check |
| Emin değilim | Kamera bu anı net göremedi. | `white` | Soft wave |
| Hayır | Göze girmemiş görünüyor. + Ne yapacağını doktoruna ya da eczacına sor. | `peach` | Dash |

- "Emin değilim" is a normal result. Do not use a warning icon, red, or an error sound.
- Cloud: "Buluta kaydedildi" (cloud + check) or "Buluta kaydedilemedi" (cloud + dash). Do not show a success message before the upload is confirmed.

#### 5.8 Face lost
Message "Yüzün görünmüyor. Kameraya doğru bak.", dashed oval on the camera, face icon in the panel. Return to the previous step as soon as the face is back.

### 6. Warnings

| Key (suggested) | Text (exact) | Size | Background |
|---|---|---|---|
| `FACE_MISSING` | Yüzün görünmüyor. Kameraya doğru bak. | 32 sp | `lavender` |
| `HEAD_STRAIGHT` | Başını dik tut ve kameraya düz bak. | 32 sp | `lavender` |
| `EYE_HIDDEN` | Gözün görünmüyor. Elini ya da saçını gözünün önünden çek. | 28 sp | `lavender` |
| `BOTTLE_MISSING` | Şişe görünmüyor. Şişeyi kameranın görebileceği yerde tut. | 28 sp | `lavender` |
| `TOO_DARK` | Ortam karanlık. Işığı aç. | 32 sp | `lavender` |
| `TOO_CLOSE_TO_CAMERA` | Kameraya biraz fazla yakınsın, biraz geri çekil. | 32 sp | `lavender` |
| `TOO_FAR_FROM_CAMERA` | Kameraya biraz yaklaş. | 32 sp | `lavender` |
| `TILT_BACK` | Başını biraz daha geriye yatır. | 32 sp | `lavender` |
| `TILT_FORWARD` | Başını biraz öne getir. | 32 sp | `lavender` |
| `HOLD_STEADY` | Telefonu sabit tut. | 32 sp | `lavender` |
| `TIP_NOT_ALIGNED` | Şişenin ucu gözünün tam üstünde değil. | 32 sp | `lavender` |
| `TIP_TOO_CLOSE` | Şişenin ucu gözüne çok yakın. Biraz uzaklaştır. | 32 sp | `peach` |
| `CLOSE_EYE` | Gözünü yavaşça kapat. Süre bitince haber vereceğim. | 28 sp | `lavender` |
| `DO_NOT_SQUEEZE` | Gözünü sıkma, hafifçe kapalı tut. | 32 sp | `lavender` |
| `TIME_UP` | Süre doldu. Gözünü açabilirsin. | 32 sp | `mint` |

Show one warning at a time. Use the app's existing logic to choose which one, and show the text at the moment its voice clip starts.

**Texts added in this design that have no voice clip yet:** "Ölçü alıyorum", "Sesimi dinle", "Tamamlandı", "Damlatabilirsin" (the klink comes with it, on purpose without words), the opening sentence, and the result texts.

### 7. Accessibility

- Give DAMLA the content description "Damla düğmesi. Damlatınca bas."
- Mark dial, glow and icons as decorative: the message already says the same thing.
- If TalkBack is on, do not announce the warning text while the recorded clip is playing.
- Haptics help when the user cannot look: one short pulse with a drop the camera found, one on the DAMLA press, a longer one when time is up.

### 8. Icons

View box 96 × 96. Stroke `#23295E`, width 6, round caps and joins. Path data can go straight into an `ImageVector` or a vector drawable; draw dashed paths with `PathEffect.dashPathEffect`, since vector drawables do not support dashes.

**FACE_MISSING**

```
d="M20 44A28 30 0 0 1 76 44C76 66 64 78 48 78S20 66 20 44Z"  fill=#B9CFF7  dash=9,11
d="M38 40V42M58 40V42M38 58Q48 65 58 58"  fill=none
```

**HEAD_STRAIGHT**

```
d="M20 44A28 30 0 0 1 76 44C76 66 64 78 48 78S20 66 20 44Z"  fill=#B9CFF7
d="M38 40V42M58 40V42M38 58Q48 65 58 58M48 88V92M48 4V8"  fill=none
```

**EYE_HIDDEN**

```
d="M12 48Q48 6 84 48Q48 90 12 48Z"  fill=#B9CFF7
d="M48 38A10 10 0 0 1 48 58A10 10 0 0 1 48 38ZM18 80L78 16"  fill=none
```

**BOTTLE_MISSING**

```
d="M37 16H59Q62 16 62 19V48L54 58L51 74H45L42 58L34 48V19Q34 16 37 16Z"  fill=#B9CFF7
d="M34 30H62M8 26V8H24M72 8H88V26M88 70V88H72M24 88H8V70"  fill=none
```

**TOO_DARK**

```
d="M38 68V62C30 56 25 49 25 40A23 23 0 0 1 71 40C71 49 66 56 58 62V68Z"  fill=#B9CFF7
d="M40 80H56M44 90H52"  fill=none
```

**TOO_CLOSE_TO_CAMERA**

```
d="M16 20H34Q40 20 40 26V70Q40 76 34 76H16Q10 76 10 70V26Q10 20 16 20Z"  fill=#B9CFF7
d="M52 48H88M73 32L89 48L73 64"  fill=none
```

**TOO_FAR_FROM_CAMERA**

```
d="M16 20H34Q40 20 40 26V70Q40 76 34 76H16Q10 76 10 70V26Q10 20 16 20Z"  fill=#B9CFF7
d="M88 48H54M69 32L53 48L69 64"  fill=none
```

**TILT_BACK**

```
d="M30 50L16 56L27 66A24 24 0 1 0 30 50Z"  fill=#B9CFF7
d="M22 30Q46 2 74 24M77 8L76 27L57 27"  fill=none
```

**TILT_FORWARD**

```
d="M30 50L16 56L27 66A24 24 0 1 0 30 50Z"  fill=#B9CFF7
d="M78 26Q50 2 24 22M20 6L21 25L40 25"  fill=none
```

**HOLD_STEADY**

```
d="M36 12H60Q68 12 68 20V76Q68 84 60 84H36Q28 84 28 76V20Q28 12 36 12Z"  fill=#B9CFF7
d="M12 32V64M84 32V64"  fill=none
```

**TIP_NOT_ALIGNED**

```
d="M36 18A30 30 0 0 1 36 78A30 30 0 0 1 36 18Z"  fill=none  dash=9,11
d="M78 30C78 30 90 44 90 52A12 11 0 0 1 66 52C66 44 78 30 78 30Z"  fill=#B9CFF7
d="M58 48H34M44 38L34 48L44 58"  fill=none
```

**TIP_TOO_CLOSE**

```
d="M36 8C36 8 64 42 64 60A28 27 0 0 1 8 60C8 42 36 8 36 8Z"  fill=#FFDDBC
d="M36 46A14 14 0 0 1 36 74A14 14 0 0 1 36 46Z"  fill=none  dash=9,11
d="M82 72V26M70 38L82 25L94 38"  fill=none
```

**CLOSE_EYE**

```
d="M12 42Q48 82 84 42"  fill=none
d="M20 60L14 70M37 69L34 81M59 69L62 81M76 60L82 70"  fill=none
```

**DO_NOT_SQUEEZE**

```
d="M12 42Q48 82 84 42"  fill=none
d="M28 82Q38 72 48 82T68 82"  fill=none
```

**TIME_UP**

```
d="M12 48Q48 6 84 48Q48 90 12 48Z"  fill=#B9CFF7
d="M48 38A10 10 0 0 1 48 58A10 10 0 0 1 48 38Z"  fill=#23295E
```
