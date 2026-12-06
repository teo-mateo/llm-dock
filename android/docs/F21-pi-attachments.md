# F21 · Pi composer image attachments

**Mockup:** none — placement follows F19's `PhoneSession` footer · **Depends on:** F18, F19, F14 (import pipeline), backend #512 phases 1–3 · **UI:** issue #512 phase 5

The session composer attaches images next to the draft. The phone uploads each picked image to the
dashboard at pick time and sends only the returned references, so pi receives the bytes from the
dashboard over its own channel. The transcript stays count-only (plan R4): the mirrored
`user_message` carries `image_count`, and the bubble renders `+N images` — the app never receives
image bytes back, and there is no endpoint that would give them to it.

---

## F21-R1 · Attach and stage (Must)

An attach control opens a sheet offering **Photo library** (`PickVisualMedia`) and **Take photo**
(`TakePicture`). Both land as URIs through F14's `AttachmentImporter`, which already downscales to a
1568 px long edge at JPEG q85 (`core/attachment/ImageConversion.kt`); this feature adds no second
conversion path. Each accepted pick becomes a chip with `UPLOADING` → `READY` or `FAILED`, and the
upload starts at pick time, not at send. A chip can be removed before sending. An ended session keeps
its read-only line and shows no attach control.

**Acceptance criteria**

- [x] The attach control stays available while a send is in flight, and nothing staged during it is lost.
- [x] The sheet offers exactly the two sources and each produces a staged chip.
- [x] The upload fires at pick time; the chip shows `UPLOADING` until the response arrives.
- [x] A failed upload marks the chip `FAILED` and sets a notice; the draft survives.
- [x] Removing a chip drops it by index and it is not sent.
- [x] Picks are re-encoded through `AttachmentImporter` (1568 px / q85), not re-implemented.
- [x] An ended session shows no attach control.

## F21-R2 · Send gating and outcome handling (Must)

Send is enabled when *(draft non-blank OR ≥ 1 `READY` image) AND no upload pending AND not already
sending*. An image-bearing send posts the ready ids on the same `/messages` endpoint as text; the app
sends no command-kind field — the dashboard picks `send_message_images`. On `Done`/`Pending` the draft
clears and **exactly the chips that were sent are removed** — a chip staged while the send was in
flight stays staged, and a chip that failed upload stays visible as failed. On any rejection the draft
and every chip are kept, so nothing typed or attached is lost. Chips are addressed by id, never by
position. Staged images are not persisted across process death.

**Acceptance criteria**

- [x] Send is blocked while any upload is pending, then carries the id.
- [x] An image-only send posts blank text with the ready ids.
- [x] A send with text and images clears the draft and the sent chips on `Done`.
- [x] An image staged while a send is in flight survives the settle and is not sent.
- [x] A failed chip is still there after a settled send.
- [x] A rejection keeps the chips and the draft.
- [x] Removal addresses the chip by id, so a list change cannot drop the wrong one.
- [x] `canSend` needs text or a ready image and no pending upload.
- [x] The app sends no command kind; the dashboard selects it from the body.

## F21-R3 · Caps (Must)

`MAX_PI_ATTACHMENTS` (8) is enforced at pick time — the ninth pick is refused with a notice. A decoded
image over `MAX_PI_ATTACHMENT_BYTES` (4 MiB) is refused before upload with a notice. Both are
backstops after the importer's downscale, and neither is ever silent.

**Acceptance criteria**

- [x] A pick over the cap is refused with a notice.
- [x] An oversized pick is refused before upload.
- [ ] The refusals were exercised on a device (nine picks / a > 4 MiB decode).

## F21-R4 · Upload contract and typed errors (Must)

`POST /api/pi/sessions/<session_id>/attachments` with a data URL returns
`{id, mime_type, size_bytes}`. `Rejection` covers the send-path codes (`invalid_attachments`,
`attachment_not_found`, plus `attachment_fetch_failed` on the failed-send text) and the upload codes
(`invalid_body`, `invalid_attachment`, `attachment_too_large`, `unknown_session`) with named lines in
`PiCommandTexts.kt`; no code is folded into `OTHER`. The set mirrors
`dashboard/routes/pi_remote.py:COMMAND_ERROR_STATUS` — it was read from the server, not invented.

**Acceptance criteria**

- [x] Upload happy path returns and stores the server id on the staged entry.
- [x] Each typed upload/send error maps to its own notice text.
- [x] A rejected upload marks the chip failed and never reaches send.
- [x] An unknown session id surfaces as the typed refusal, not a generic failure.

## F21-R5 · Transcript stays count-only (Must)

No transcript code changed. `PiTranscript` reads `image_count` off the mirrored event and
`PiItemViews` renders the `+N images` footer, so an image-only message renders as an empty bubble with
that footer, live and after the transcript is rebuilt.

**Acceptance criteria**

- [x] A mirrored `user_message` with `image_count` renders the footer.
- [x] An **image-only** bubble (empty text) renders live on a device.
- [x] The same image-only bubble renders after a cold app restart, from replay.

## F21-R6 · Share an image into the open session (Should)

An image-bound share arriving while the session screen is open goes to that session's composer rather
than starting the chat-target flow. Because the top-level routing defers on the *route*, the session
screen owns whatever it deferred, and `shareIngestFor` is the one rule that decides what happens to it:
**stage** when the session can take commands, **refuse visibly** (`Session ended — image not attached`
rendered under the read-only line) when the dashboard is known not to be live, **hold** in every
transient state. A held share is not stranded: the routing re-evaluates when the session screen closes,
so leaving it sends the share to the normal picker.

**Acceptance criteria**

- [x] The decision is one pure rule over the session state, not a branch in the composable.
- [x] A live, current session stages; a known-ended session gets the typed refusal and the share is consumed.
- [x] A not-yet-current session holds the share, and closing the session screen releases it to the picker.
- [x] A shared draft stages its images and merges its text.
- [x] A shared draft with blank text keeps the draft.
- [x] A shared draft over the cap refuses the rest; an oversized shared image is refused while the rest stage.
- [x] On a real device, a share from a real content provider is read, imported, and reaches the open session (three repeats; see the real-device notes). The staged chip itself was screenshotted on the emulator through the picker path, not on the phone — on the phone each shared image was sent before it could be captured.

---

## Endpoints used

| Method | Path | Use |
|---|---|---|
| POST | `/api/pi/sessions/<session_id>/attachments` | Upload one image — body `{data_url}` → `{id, mime_type, size_bytes}`; 400 `invalid_body`/`invalid_attachment`/`attachment_too_large`, 404 `unknown_session` |
| POST | `/api/pi/sessions/<session_id>/<instance_id>/messages` | Send or steer — body `{text}` or `{text, attachments: [<id>]}`; 200/202 and 409/429/503/400 outcomes |

Uploads are session-scoped: an id minted for one session is `attachment_not_found` on another, and the
dashboard purges them by session and by TTL, which is why the transcript carries a count and no ref.

## Verification notes

Gates, on `feat/issue-512-pi-attachments-phase2` at `ce25c0f` (2026-12-05):

- `:app:testDebugUnitTest --rerun` — 133 suites, **1197 tests, 0 failures** (forced rerun, not
  `UP-TO-DATE`). Feature coverage: `PiAttachmentsRepositoryTest`, `PiSessionAttachmentsTest` (16
  staging/gating/cap/share cases), `PiCommandsRepositoryTest`, `PiCommandTextsTest`,
  `ImageConversionTest`, `PiTranscriptTest`.
- `:app:assembleDebug` — up to date and green on this tree.
- `pytest -k pi_remote` (dashboard) — 278 passed.
- `python3 -m unittest discover -s tests` (android-fixtures kit) — 42 tests, OK.

Device: `emulator-5554` against the **real** dashboard (`http://10.0.2.2:3399`), a real model
(`llm-dock/qwen38-flash-next-nvfp4`) and a real live pi session — deliberately not the fixture, so the
whole chain is exercised. Two image-only sends through *Photo library → chip → send*:

- `pi_attachments` rows `4f767fd4…` and `87d76cfd…`, `image/jpeg`, 1056 B each (downscaled by the
  importer from the 64×64 PNG source).
- `pi_commands`: two `send_message_images`, both `ok=1 outcome=done`, the first completing in 42 ms.
- Mirrored events: `{"text": "", "image_count": 1, "origin": "extension"}`.
- `pi-image-only-bubble-092643.png` — the empty bubble with `+1 image`, rendered live.
- `pi3-cold-restore-093641.png` — the same bubble after `force-stop` + cold reopen, from replay.

Review round on PR #515 (2026-12-05, request changes). Four code findings, all confirmed against the
tree before being changed:

| finding | fix | test |
|---|---|---|
| chips staged during a send were uploaded, never sent, and vanished on settle (`send()` cleared the whole list) | settle removes only the ids that were sent | `an image staged while a send is in flight survives the settle` |
| failed chips were cleared silently by the same line | same fix — a failed chip is not in the sent set, so it stays | `a failed chip stays visible after a settled send` |
| chips were removed by index, racing a list change | `onRemoveAttachment(id: Long)` through the strip, composer and screen | `removing a chip drops it by id` |
| a share deferred to an ended session was staged by nobody and routed by nothing | `shareIngestFor` (stage / refuse visibly / hold) + the routing re-evaluating when the session screen closes; the ended-session branch of `PiComposer` now renders the notice | `PiShareIngestTest` (5 cases), `a share refused for an ended session names why` |

Dashboard: `/v1/attachments` returned any id's bytes without checking the row's `session_id`, while
the send path enforced ownership. Now a foreign id is `unknown_attachment`, tested in both directions
(`test_attachment_fetch_refuses_an_attachment_of_another_session` fails against the previous line).

**Real-device share intake (R6), 2026-12-05, OnePlus 13R (Android 16) against the live dashboard.**
A 15,342 B JPEG indexed as a genuine MediaProvider row was shared from the OnePlus Gallery
(*open image → Share → LLM-DockChat*) into a session screen that was already open on that session,
three times. Each time: the app read the URI, imported it to 11,099 B (the importer's q85 re-encode),
uploaded it with `session_id` set to the open session, and the message reached pi — `pi_commands`
three × `send_message_images`, `ok=1 outcome=done`, mirrored as `{"text":"","image_count":1,
"origin":"extension"}`, and rendered on the phone as an image-only `+1 image` bubble.

That also corrects a wrong attribution made earlier in this feature's own notes, and it matters for
whoever re-runs this test. The AVD attempts and one `adb shell am start -a android.intent.action.SEND
--grant-read-uri-permission` attempt on the phone all produced the app's typed *"That image could not
be read"* card, and were blamed on synthetic MediaStore rows. That was wrong: on this phone the row was
real and provably readable (`content read` on the URI returned the file's full 15,342 bytes), and the
shell-launched share still failed. **The discriminator is the sender, not the row** — the app declares
no media permissions and lives entirely on the share's URI grant, which a real sharing app conveys and
an `am start` from shell does not. Drive this test from a real gallery app; `am start` cannot produce a
readable share on current Android.

Outstanding, named rather than glossed:

- **Camera leg (R1).** `Take photo` was never exercised; it shares the intake path with the picker, but
  no device evidence exists for the `TakePicture` contract.
- **Cap refusals on device (R3).** JVM-only.
- **The staged chip on a real display.** Proven on the emulator through the picker; on the phone every
  shared image was sent before its chip could be screenshotted.
- **Images inside the bubble.** Count-only rendering is the plan's R4, not a gap: no attachment ids or
  bytes appear in the mirror event and no dashboard route serves attachment bytes to a client
  (`/v1/attachments` is dashboard→extension over the Unix socket). Rendering the picture would need ids
  in the mirror event plus an authed byte-returning GET and a retention decision against the TTL purge —
  a new requirement, outside this feature.
