# STATE.md — Earbuds ANC
Last Updated: 2026-12-13

## ONE-LINE STATUS
Phase 2 — app v0.1 skeleton builds green on GitHub Actions; signing key made on G14. Waiting on: repo secrets, public-vs-private decision for updater, HCI capture.

## DEVICE
| Field | Value |
|---|---|
| Brand / model | CMF by Nothing — CMF Buds Pro 2 |
| Model code | TBD — B172 (tested by community) or B187 (newer, untested). Check Nothing X → device info |
| SoC / ANC chip | Unknown — not published. Hybrid ANC, up to 50 dB, 6 mics (3 per bud), adaptive ANC + leak compensation |
| Codecs | LDAC, AAC, SBC. No LE Audio |
| Firmware version | 1.0.1.59 (live log 2026-12-14) |
| Official app | Nothing X (Android, v3.5.x) |
| Transport | Classic BT RFCOMM, Nothing "0x55" binary protocol — no root needed on Android |
| ANC modes (firmware) | Off / Transparency / ANC Low / Mid / High / Adaptive |
| Dial settings | Stored in the buds, not the phone: set once, works with any phone/tablet |
| Other settings | EQ presets + custom EQ, enhanced bass, spatial audio, in-ear detection, low latency, find my buds, gestures, smart dial, fit test |
| Existing open-source support | Gadgetbridge (nightly, "mostly supported"), BudsLink (B172 tested), something-x, EarA, ear (web) |

## PLATFORMS
- **Primary: Android app for Pixel 9** (Kotlin + Jetpack Compose)
- Dev host: Arch Linux (ASUS ROG G14)

## WHAT EXISTS RIGHT NOW
- [x] AGENTS.md, HANDOFF.md, docs scaffold
- [x] MemPalace wing `earbuds_anc`
- [x] Device identified
- [ ] Model code + firmware version confirmed
- [x] GitHub repo vrapatel2002/earbuds-anc (private), cloned at ~/Projects/earbuds-anc, registered in code-review-graph
- [x] Android app skeleton: UI, RFCOMM connect, foreground service, QS tile, crash→issue, log export, self-updater
- [x] CI (tests + debug APK) green; release workflow on v* tags
- [x] Release keystore at ~/.config/earbuds-anc/ (SHA-256 9D:E1:18:D4…:B0:77)
- [x] Actions secrets set (via gh on G14)
- [x] v0.1.0 released (signed APK on GitHub Releases); repo made public so the updater can see it
- [~] Reel scroll: v0.2.0 rotate → next/previous CONFIRMED working by Vratik (2026-12-14). v0.3.0 adds scroll mode (hold), presses (next / previous / like), held volume — built, NOT device-tested
- [ ] First release v0.1.0 installed on Pixel 9
- [ ] Baseline ANC measurement
- [x] Kotlin `proto` module (frame/CRC/decoder, ANC, listening mode, custom EQ, battery, wear, serial→model) + tests
- [ ] Protocol confirmed on Vratik's unit

## WHAT'S NEXT
1. Confirm model code (B172/B187) + firmware version.
2. HCI snoop on Pixel 9: switch Nothing X through Adaptive, fit test, low latency, bass, spatial, in-ear, gestures → fill unknowns in RESEARCH.md.
3. Quick real-device check from Arch: `python something-x` or a tiny script sending handshake → setAnc(HIGH) (Nothing X closed).
4. Phase 2: Android `:app` module (needs Android SDK on G14).

## LAST SESSION SUMMARY
- 2026-12-14: v0.4.2 — live log: HOLD TOGGLE PROVEN (`reel scroll mode OFF/ON in com.instagram.android` on holds, ANC put back with `ANC set ACK`). Bonus finding: after a hold the buds report ANC payload `01 04 00 02 04 00` = mode 4, which BudsLink lists as ADAPTIVE → Adaptive wire value is almost certainly 4 (not yet added to `AncMode`; our restore currently relies on the old known mode). Vratik: volume still moves while scrolling. Cause is physical: turn can only be 'volume' or 'nothing' in the buds, and the buds apply the step before the phone knows; no knob event is pushed over RFCOMM (no `rx` lines during turns). So v0.4.2 adds a switch 'Turning scrolls too': OFF = on entering scroll mode the app writes dial turn = nothing (`Buds.setDialTurn`), on leaving writes it back to volume; scrolling is then single / double press and the volume cannot move. Needs the buds connected in the app; otherwise falls back to turn-scroll. He was still on v0.4.0 (350 ms restore) when he reported, so the 100 ms version is untested. Triple = like still not seen in a log.
- 2026-12-14: v0.4.1 — v0.4.0 PROVEN on the real buds via live log (Tab S9+, buds connected in the app there, vendor UUID aeac4a03-…): gesture read matched his Nothing X settings, the set button wrote 5 slots (5 ACKs) and the read-back is correct; turn → `reel vol dial 5 -> 6`, scroll, `restore 6 -> 5` every time (no drift: each click starts from 5 again, so the set-back reaches the buds); single = NEXT ×3, double = PREVIOUS ×1 both scroll. Vratik: works, but the turn still nudges the volume. That is the one-step blip between the buds changing their own volume and our set-back; delay cut 350 → 100 ms. Samsung's volume slider popup can't be hidden. NOT yet seen in a log: hold (EVT_ANC) toggle, triple (play/pause → like). ⚠️ Writing dial hold = 0x0A also flipped both buds' hold from 0x14 (two-mode pair) to 0x0A (all three modes) — the firmware seems to share the noise-control variant; his bud hold now cycles all three ANC modes.
- 2026-12-14: v0.4.0 — Vratik had switched the dial's volume OFF in Nothing X (why turn-to-scroll died) and asked to reverse-engineer the dial settings so Nothing X isn't needed. Not guessed: gesture GET `0xC018` / SET `0xF003` and the case-dial table taken from two independent open-source projects (BudsLink, ear-web) — see RESEARCH.md. App now reads the gesture table on connect (shown in the Reel scroll card, logged raw) and has a button "Set dial for reel scroll": single = skip forward, double = skip back, triple = play/pause, turn = volume, hold = noise control (untouched if already noise control). Writes only on that tap, only values from `Dial`, only after the buds reported all five dial slots. `setGesture` refuses anything outside the table (tested). NOT yet run against the real buds.
- 2026-12-14: v0.3.3 — FIRST LIVE LOG (Tab S9+, SM-X810, Android 16, v0.3.2): phone volume buttons fix proven (6/6 real change, no scroll). Dial: only `KEYCODE_MEDIA_NEXT` ever arrives, and Vratik says that is his DOUBLE press — so the buds' own dial mapping has double = skip forward; single and triple send nothing that reaches us (mapping still unknown, Nothing X not used). Dial turn sends no volume change to the tablet at all. Then keys stopped arriving with scroll mode still ON and nothing logged for 5 min. v0.3.3: re-claims media keys every 20 s while scrolling (silent 0.2 s track), logs `reel alive` and `reel app open` so a silent log means the service is not running / mode not on. OPEN: single→next needs the dial itself remapped (Nothing X) or the gesture-set command captured — never send a guessed command (AGENTS safety rule).
- 2026-12-14: v0.3.2 — Vratik: phone volume buttons scroll reels (buds not even in use). Cause found by reading the code: phone-button detection was a single 400 ms window after the key event. A HELD button keeps changing volume with no further key events (repeats are made after the accessibility filter), and a late `VOLUME_CHANGED` broadcast also falls outside 400 ms → treated as a dial click. Fix: `phoneButton()` = true from key DOWN until 1.2 s after key UP. Logged as `reel phone key`. If phone buttons STILL scroll, `reel phone key` will be missing from the log = onKeyEvent is not being delivered at all (then: re-toggle the accessibility service; otherwise the design needs a different signal). Not device-tested.
- 2026-12-14: v0.3.1 — Vratik tested v0.3.0: hold/mode works, DOUBLE press (previous) works, SINGLE (next) and TRIPLE (like) do nothing, volume still changes when turning. No log seen yet (Live debug ID not shared), so both fixes are best guesses: (a) presses — session now also answers transport-control calls (onSkipToNext/onPlay/onPause/onStop/onFastForward/onRewind) and more key codes, every key/control is logged (`reel key`, `reel control`); (b) volume — restore moved out of the change event to one delayed set 350 ms after the dial stops (theory: an instant set-back is not forwarded to the buds, so the phone index and the buds' real volume drift apart). `reel vol` lines log every step. Next: read the live log before any further guess.
- 2026-12-14: v0.3.0 — Vratik: v0.2.0 works but volume also moved; wants single = next, double = previous, triple = like, hold = switch scroll on/off. Built: scroll MODE (off by default in the app; hold toggles it via the buds' own ANC event `EVT_ANC` → `Buds.onDeviceAnc`, ANC is put back), volume HELD at the level from mode entry (fixes the drift: v0.2.0 skipped the restore whenever the active window read null), presses caught as media keys by a MediaSession that exists only while scroll mode is on (+0.2 s silent AudioTrack so Android routes keys to us; relies on Instagram/TikTok having no media session of their own — NOT verified on device). Side effect: a bud press-and-hold in Instagram also toggles scroll mode instead of changing ANC. Fallback switch "start scrolling as soon as the app opens" for when the hold can't be seen (tablet / buds not connected in the app).
- 2026-12-13: v0.2.0 — Reel scroll. `ReelScroll.kt` accessibility service: dial (rotate = Volume) changes media volume one step → app restores the volume and swipes. Scoped to Instagram + TikTok (`APPS`); phone volume keys excluded via key-event timestamp. Vratik asked for it in this app (outside the ANC levers, his call). Needs: dial rotate set to Volume (Nothing X once if it was never set — our app can't write gestures yet), accessibility permission (sideloaded app: App info → ⋮ → Allow restricted settings first). Untested on device; also intended for the Tab S9+.
- 2026-11-23: v0.1.1 released — Live debug (opt-in ntfy.sh stream). docs/TESTING.md checklist added. Vratik uninstalled Nothing X to test our app alone. Awaiting first real-device test + Debug ID.
- 2026-11-22: Repo public. gh logged in on G14; secrets set; v0.1.0 released. NOTE: cloud sandbox can't push tags — push tags from G14 (`git push origin vX.Y.Z`).
- 2026-11-22: Repo created + pushed. Android app skeleton, CI, release workflow, self-updater, crash reporting written; CI green first run. Keystore generated on G14. Claude's GitHub connection can't set Actions secrets or create repos.
- 2026-11-21: Project created. Docs modeled on luminos-os.
- 2026-11-21: Decided: own app, not a modded Nothing X. Wrote `proto/` (pure Kotlin) ported from something-x (MIT); 12 tests pass via kotlinc. Adaptive ANC wire value unknown → blocked in code until captured.
- 2026-11-21: Target set to Pixel 9 Android app. Device = CMF Buds Pro 2 using Nothing X. Goal features: smarter/stronger ANC + Apple/Samsung-style conversation awareness (auto voice passthrough). LibrePods (AirPods) used as feature/UX reference.
