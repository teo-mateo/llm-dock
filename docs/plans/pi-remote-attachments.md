# pi-remote attachments (F21, phase P6) — technical plan

Status: **plan, not implemented; design decisions made**. Written 2026-12 for
issue #512. Every "`path: symbol`" citation was read at `main` @ `e50f8a1`.
Nothing here ships code. The open design questions were decided 2026-12-04,
owner-delegated to the planning agent — see the **Decisions record** below §6.
Two decisions deviate from the issue's literal wording (D4 kind split, D5
session-scoped upload path); both are recorded there with their rationale.

Companion docs: `docs/plans/pi-remote.md` (the high-level plan; §2 delivery
identity, §3 client API incl. `pi_attachments`, §6 F21 row + ground rules R-A/R-B,
§8 flooding/audit rows), `android/docs/F19-pi-composer-and-stop.md`.

---

## 1. Goal and scope

Attach images to a message sent to a pi session from the Android app (and, per
R-B in the same phase, from the web `/v2/pi` composer): pick from the gallery,
take a photo, or share an image in. Idle session → starts a turn; working
session → steers the current run. Requirement ids are the issue's F21-R1…R6:

- **R1** attach control in the Pi composer (picker / camera / share-intake),
  removable chips, staging in session-screen state, ended sessions read-only.
- **R2** send semantics: text optional with images; upload-before-send; send
  blocked while any upload is pending; outcome handling unchanged from #376.
- **R3** caps (D3: ≤ 8 images, ≤ 4 MiB/image after downscale, text cap
  stays 32 000), enforced server-side, typed errors mapped to composer notices.
- **R4** the image reaches pi via `sendUserMessage`; the mirrored
  `user_message` carries `image_count` + `origin: "extension"`; terminal notify
  line shows the count; count-only rendering (no bytes in the mirror).
- **R5** the chain lands first (R-A): session-scoped
  `POST /api/pi/sessions/<session_id>/attachments` → `{id}` (D5), image-bearing
  sends under a new command kind `send_message_images` while `send_message`
  stays text-only (D4), `pi_attachments` storage with a `session_id` column +
  purge/expiry (D6), delivery-FIFO `contentHash(text, imageCount)`, audit
  digest covers references, old extensions typed-error (never silently
  degrade), contract fixtures updated in the same PR.
- **R6** web parity in the same phase or first (R-B).

**Non-goals** (issue): audio/voice (F22/P7), non-image files, model/thinking
(F24/P6 other half), image thumbnails in the transcript (mirror carries counts,
not bytes), draft/attachment persistence across process death, terminal-side UI
beyond the notify line.

**Constraints**: no comments in new code beyond the repo's narrow policy
(root `AGENTS.md` *Comments*); files ≲ 200 lines (architecture rule 4);
double-quoted strings; pure core / thin shell (rule 1); one owner per contract
(rule 6) — `pi-extension/src/protocol.ts` owns UDS wire names,
`pi_remote/contract.py` owns the server side, `schema.py` owns the tables.

---

## 2. Verified current behavior

All of the following was read in the tree at `e50f8a1`; the two green-baseline
commands in §5 were run.

### 2.1 The chain is text-only end to end

| Hop | Evidence |
|---|---|
| Client API | `dashboard/routes/pi_remote.py:session_messages` posts `{"text": text}` only; `pi_remote/api_json.py:parse_message_body` requires `text` a non-blank string ≤ `MAX_MESSAGE_TEXT = 32000`, else `invalid_text`; non-object body → `invalid_body`. |
| Command queue | `pi_remote/client.py:send_command` gates on liveness (`pi_session_offline`), `SUPPORTED_COMMANDS = {"send_message", "abort", "answer_prompt"}`, rate limiter, then `command_queue.enqueue(key, kind, args)`; `command_queue.py:CommandQueue` holds `QueuedCommand.args` in memory, `max_per_key = 50`, redelivers a command with no result 30 s after it was handed out (`redeliver_after_ms = 30000`). |
| Audit | `pi_remote/command_store.py:CommandStore.record` SHA-256-digests `json.dumps(args, sort_keys=True)` into `pi_commands.args_digest`; `handler.py:_command_results` completes rows from extension results. |
| Extension dispatch | `pi-extension/src/commands.ts:dispatch` — unknown kind → typed `unsupported_command` result; throwing handler → `failed`. `command-poller.ts` dedupes by `command_id` (last 200 results) and re-posts results. |
| Send handler | `pi-extension/src/send-message.ts:createSendMessageHandler` — validates `args.text` only (non-blank, ≤ 32 000, else `invalid_args`); idle → `port.send(text, "turn")`; busy → steer + `delivery.track(id, text, 0, now)` — **image count hard-coded 0**; notify line `"📱 " + text.slice(0, 80)`. |
| Wire to pi | `pi-extension/src/session-runtime.ts` `sendPort.send` maps to `pi.sendUserMessage(text, {deliverAs?, expandPromptTemplates: false})` — string content only. |
| Delivery FIFO | `pi-extension/src/delivery.ts` — `contentHash(text, imageCount) = JSON.stringify([normalizedText, imageCount])`; `track/observe/settle/pending` all already take or carry `imageCount`; `settle()` returns entries for the runtime to re-send as `"turn"` (`session-runtime.ts` `handle`, `agent_settled` branch). `Tracked` holds `{commandId, contentHash, sentAt, resent, text}`; the entries array is **unbounded**. |
| Mirror | `pi-extension/src/mirror.ts:onInput` emits `user_message` with `image_count = event.images?.length ?? 0` and `origin = source === "interactive" ? "terminal" : "extension"`; `pi-extension/src/message-content.ts:userMessageContent` counts `type === "image"` parts for `delivery.observe`. |
| Android transcript | `feature/pi/transcript/PiTranscript.kt:65` reads `image_count` off the event payload; `feature/pi/PiItemViews.kt:48` renders the `+N images` footer. Checkpoint replay stores event payloads, so the field survives a restore with no change. |
| Android send | `data/PiCommandsRepository.kt:send` posts `PiMessageRequestDto(text)` (`data/dto/PiCommandDto.kt:15` — `text` is the only field); `feature/pi/PiSessionViewModel.kt:send` blocks on `draft.isBlank()`, clears draft on `Done`/`Pending`, keeps it on rejection; `feature/pi/PiCommandTexts.kt` + `data/model/PiCommandOutcome.kt` map typed errors (`invalid_text` → `Rejection.INVALID_TEXT`, 409/429/503 → typed, else `OTHER`). |
| Web composer | `dashboard/frontend/src/components/pi/PiComposer.jsx` — `canSend = text.trim().length > 0 && !sending`; `PiPage.jsx:handleSend(text)` → `sendPiMessage` → `utils/piCommands.js:commandOutcome` (maps 200/202/400 `invalid_text`/409/429/503). |

### 2.2 pi already accepts images; nothing from P6 exists yet

- pi's API: `SendUserMessageHandler = (content: string | (TextContent | ImageContent)[], options?) => void`
  (`/github/earendil-works/pi/packages/coding-agent/src/core/extensions/types.ts:2158`),
  `ImageContent = {type: "image", data: base64, mimeType}`
  (`packages/ai/src/types.ts:446`). The input mirror event carries
  `images?: ImageContent[]` (`types.ts:967`) — the field `mirror.ts:onInput` already counts.
- No `pi_attachments` table, no `/attachments` route, no image field anywhere
  in `pi-extension/src/` or `dashboard/pi_remote/` (repo-wide grep: zero hits
  outside this plan's target files).

### 2.3 Limits that bound a design with images

- **UDS listener**: `pi_remote/listener.py:_handle` enforces the 1 MiB body cap
  **only on `/v1/events`**; every other path reads `Content-Length` bytes whole
  with no cap. Responses are uncapped. Socket is 0600 under 0700; filesystem
  permission is the extension's auth; every route also does a live-instance
  check (`handler.py` → `registry.touch`).
- **Extension transport**: `pi-extension/src/transport.ts:postJson` — JSON over
  `node:http` `request({socketPath})`, response accumulated as a string, no
  local size limit; poller timeout is `waitMs + 5000`.
- **Command queue memory**: `QueuedCommand.args` is a plain dict held in the
  in-memory queue (`command_queue.py`), re-serialized on every poll delivery
  and every 30 s redelivery.
- **Delivery FIFO memory**: `delivery.ts` entries are unbounded; a busy
  session that never settles accumulates one entry per tracked send (rate
  limit is 10/min/session, `limits.py:RateLimiter` default).
- **Flask**: app-wide `MAX_CONTENT_LENGTH` is ~105 MB
  (`chat/project_files.py:48`, set in `init_chat`) — multi-MiB JSON bodies are
  fine.
- **Chat's inline-image precedent** (the alternative shape):
  `chat/message_routes.py:send_message` takes `images = data.get("images", [])`
  — data URLs inline in the JSON body — and stores them in the durable message
  row (`images_json`); `chat/llm_proxy.py` re-emits them as `image_url` parts
  to the engine. Its consumer is a persistent row, not the pi relay path.
- **Android image pipeline** (proven, F14/#435):
  `core/attachment/ImageConversion.kt` — `ImageDecoder` with
  `setTargetSampleSize` (12 MP originals never fully materialise), orientation
  applied by the decoder, downscale to `MAX_ATTACHMENT_EDGE_PX = 1568`,
  JPEG q85, `data:image/jpeg;base64,…`; `AttachmentImporter.import(uri)` runs
  it off the main thread; `core/attachment/ConversationAttachments.kt` /
  `AttachmentStaging.kt` are the chat-side staging contracts (conversation-
  keyed; pi staging is session-screen state, not a conversation).
- **Web chat composer does NOT downscale**: `ChatInput.jsx:addImageFile` reads
  the raw file with `FileReader.readAsDataURL` — a 12 MP phone photo uploads
  raw. Chat tolerates it (no server cap under 105 MB); a 4 MiB pi cap does not
  (§3.5).
- **Sweeper**: `pi_remote/sweeper.py:StaleSweeper.sweep` owns the only purge —
  first sweep after start, then at most hourly (`PURGE_INTERVAL_MS = 3600000`),
  currently purging `pi_events` older than 30 days
  (`event_store.py:RETENTION_MS`) and closed prompts. Session delete
  (`client.py:delete_session`) drops queued commands and their audit rows and
  refuses while the instance is live (`pi_session_live`).

### 2.4 Checks actually run (baseline, hermetic)

- `dashboard: pytest tests/test_pi_remote_api_json.py tests/test_pi_remote_command_queue.py tests/test_pi_remote_sweeper.py` → 25 passed.
- `pi-extension: node --experimental-strip-types --test test/send-message.test.ts test/delivery.test.ts test/commands.test.ts` → 0 failures.
- Size probe (§3.5) with the dashboard venv's PIL.

---

## 3. Proposed design and contracts

The sections below were written as recommendations; each now carries its
**Decision** (2026-12-04, owner-delegated to the planning agent — full record
after §6). Where a decision deviates from the original recommendation, the
deviation is stated in place.

### 3.1 Q1 — Upload shape

**Decision D1 (made): the plan/issue shape — upload → `{id}` → references in
the message body.** Not chat-style inline data URLs. **D5 modifies the path:**
uploads are session-scoped (`POST /api/pi/sessions/<session_id>/attachments`),
not the session-less path of the original issue wording — see D5's record.

Decisive evidence:

- The pi command path is a **relay with memory and redelivery**, not a
  persistent row: `QueuedCommand.args` sits in the in-memory queue, is
  re-serialized on every poll and every 30 s redelivery
  (`command_queue.py:_available`), and is digested for audit
  (`command_store.py:record`). Inline base64 would put up to ~43 MiB per
  command into all three. Chat's inline shape works because its consumer is a
  durable `images_json` column (`chat/message_routes.py`) — a persistence
  design pi commands do not have.
- Q2's fetch story needs ids anyway; ids also make the audit digest cover
  "attachment references/count" exactly as R5 asks, with zero bytes.
- Per-image typed errors and the per-chip pending/ready/failed state (R2) map
  naturally to one upload per image.

**Upload contract** (new, `routes/pi_remote.py`, `@require_auth` like every
`/api/pi` route; path per D5):

```
POST /api/pi/sessions/<session_id>/attachments
body: {"data_url": "data:image/jpeg;base64,<b64>"}   (one image per request)
200:  {"id": "<uuid4-hex>", "mime_type": "image/jpeg", "size_bytes": <int>}
400:  {"error": "invalid_body"}        body not an object / data_url missing
400:  {"error": "invalid_attachment"}  bad data URL shape, mime not in the
                                       allowlist, or base64 that does not decode
400:  {"error": "attachment_too_large"} decoded bytes > MAX_ATTACHMENT_BYTES
404:  {"error": "unknown_session"}       no pi_sessions row for <session_id>
```

The session row must exist; liveness is **not** required (same precedent as
reasoning levels — the server accepts a level for a stopped service). The
route applies the per-session upload rate bucket (D5) before decoding.

- One image per request matches the chip lifecycle (upload per pick, chip
  pending until its own success) and keeps the cap check per image.
- The data-URL body reuses the **one encoding already shared phone↔web**
  (`ImageConversion.kt` docstring; `ChatInput.jsx` posts the same shape to
  chat) — no new client-side encoder.
- Mime allowlist: `image/jpeg`, `image/png`, `image/webp` (what the phone
  pipeline and a browser file picker produce; pi passes `mimeType` straight to
  the provider). Decision: accept the three-mime allowlist as proposed.
- **Flooding (resolved by D5)**: the original caveat — R3 says "uploads count
  against the per-session rate limit" but the issue's path is session-less, so
  `RateLimiter` (keyed by session, `client.py:send_command`) cannot see an
  upload — is resolved by taking the session-scoped path (D5): the upload
  route carries a session key, so the existing limiter applies. Decisive extra
evidence for (b) found while deciding: `pi_commands` stores **only
`args_digest`** (`command_store.py:record`; `schema.py` has no args column), so
the session-delete purge cannot be derived from stored command references at
all — see §3.6/§3.7 as conformed.

### 3.2 Q2 — How the extension obtains the bytes

**Decision D2 (made): a fetch endpoint on the UDS listener; the command payload
carries ids only.** Confirms the recommendation. Not inline bytes in the
command payload.

Decisive evidence:

- The listener caps only `/v1/events` bodies (`listener.py:_handle`), and the
  poll response is rebuilt and re-sent on every 30 s redelivery
  (`command_queue.py:_available` → `handler.py:_commands_poll` →
  `commands_ok`). Inline bytes would be re-emitted per redelivery and held in
  the queue (`max_per_key = 50`) — the queue is sized for small args.
- The **settle re-send** needs the bytes again (`delivery.settle()` entries are
  re-sent from `agent_settled`, `session-runtime.ts`). With ids, the extension
  re-fetches at settle time; with inline bytes it would have to pin them in the
  unbounded `Delivery` FIFO (`delivery.ts` entries array) — 10 sends/min × a
  long busy window is a GB-scale worst case inside the pi process.
- Audit, queue memory and redelivery all stay byte-free (see Q1).
- Frame limits in hand: the fetch **request** is tiny (`{ids: [...]}`, ≤ 8
  uuids); the **response** is bounded by upload caps — ≤ 8 images × 4 MiB →
  ≤ ~43 MiB base64 worst case on a local UDS, transient in `postJson`. The
  per-image cap is enforced once at upload; the ≤ 8 count at enqueue (§3.4).
  Add a small request-side `Content-Length` cap on the new path mirroring the
  events-path pattern in `listener.py:_handle` (defensive; requests are bytes).

**Fetch contract** (new UDS path; names owned by `protocol.ts` +
`contract.py` together, as every path is):

```
POST /v1/attachments
{"protocol": 1, "type": "attachments_fetch", "session_id": …, "instance_id": …,
 "ids": ["<uuid>", …]}                        ≤ 8 ids, non-empty strings
200: {"ok": true, "protocol": 1,
      "attachments": [{"id": …, "mime_type": …, "data": "<b64, raw bytes>"}]}
400: {"ok": false, "protocol": 1, "error": "bad_frame"}          malformed
400: {"ok": false, "protocol": 1, "error": "unknown_attachment"} any id missing
404: {"ok": false, "protocol": 1, "error": "unknown_session"}    stale instance
```

Auth is the existing UDS rule: 0600 socket + live-instance check
(`registry.touch`, same as every path). Ids are uuid4-hex; fetch does not
re-check session ownership — consistent with §8's threat model (one trusted
user; a live pi instance is shell-capable anyway). Uploads carry
`session_id` (D5) for purge and rate limiting; the fetch path stays id-only.

Extension side: a new `AttachmentPort` (`fetch(ids) → parts | error`) injected
into the send handler (rule 12 — inject I/O), implemented over `postJson` on
`PATHS.attachments`. On fetch failure the command answers a typed result error
(`attachment_fetch_failed`) — the client sees `200 {ok: false, error: …}`,
which both composers already render as a `Failed` notice
(`PiCommandTexts.kt`, `piCommands.js:commandOutcome`).

### 3.3 Old-extension compatibility — the mechanism (wording deviation: accepted)

**Decision D4 (made): a separate command kind `send_message_images`; `send_message`
stays text-only and byte-identical.** Confirms the recommendation, and the
deviation from the issue's "the `send_message` body grows" wording is
**accepted** — the rationale below is why the issue's own acceptance criteria
require it.

The issue's ingest wording ("the `send_message` body grows from `{text}` to
also carry attachment references") cannot meet its own compatibility criterion:
the current handler validates `args.text` and ignores every other field
(`send-message.ts:createSendMessageHandler`) — an old extension handed
`{text: "look", attachments: […]}` with non-blank text would send text-only and
answer `ok: true`. That is exactly the silent degradation R5 forbids. A
capability field in `hello` could gate at enqueue, but then the rejection never
produces the audit row the acceptance criteria ask for.

The kind split gets both for free from existing machinery:

- Old extension: `dispatch` finds no handler for `send_message_images` →
  typed `unsupported_command` (`commands.ts:dispatch`) → result travels back
  through `/v1/command-results` → `handler.py:_command_results` →
  `command_store.complete` — **audit row with `ok = 0`, `error =
  "unsupported_command"`**, and the waiting client gets `200 {ok: false,
  error: "unsupported_command"}` (rendered as a `Failed` notice by both
  composers). This is the pattern §2 of the high-level plan already
  establishes ("Unknown kinds answer `unsupported_command`").
- New extension adds the handler; `client.py:SUPPORTED_COMMANDS` grows;
  text-only commands keep kind `send_message` and args `{"text": text}` —
  byte-identical audit digests and wire args for every existing client.
- `pi-extension/package.json` version bump (0.2.0 → 0.3.0), the pattern #447
  used. No `protocol` bump: rule 16 says a version bump ships on both sides
  together, and the kind split makes old/new coexistence safe by construction.

Alternative for the owner: capability-in-`hello` gating (additive
`capabilities: ["attachments"]` field, registry stores it, `send_command`
refuses image-bearing sends from instances without it, typed error at enqueue,
**no audit row**). Rejected above because it misses the audit-row acceptance
criterion; listed so the trade is explicit.

### 3.4 Message-body contract and validation

`parse_message_body` (`api_json.py`) grows; the text-only outcomes stay
byte-identical (same codes, same texts — `test_pi_remote_routes.py` pins them):

```
{"text": "look at this", "attachments": ["<id>", …]}   text + 1..8 images
{"text": "",            "attachments": ["<id>"]}       image-only (text blank/absent)
{"text": "look"}                                       text-only — unchanged
```

Rules (one owner: `api_json.py` for shape, `client.py` for existence):

- `attachments` absent or `[]` → today's text-only path, byte for byte.
- `text` blank or absent → requires 1..8 refs, else `invalid_text` (unchanged
  code for the text-only case; the phone sends `text: ""` for image-only, so
  blank-with-refs is valid, blank-without-refs is not).
- Non-blank text keeps today's rules: ≤ 32 000 chars, else `invalid_text`.
- `attachments` not a list, an id not a non-empty string, or more than 8 →
  `invalid_attachments` (400, new typed code).
- Referenced ids must exist → else `attachment_not_found` (400, new typed
  code). Existence is checked in `client.send_command` (it owns the store),
  which returns the error before enqueueing — the check may also require the
  attachment's `session_id` (D5) to equal the message's session, so a
  cross-session reference cannot smuggle bytes; both maps grow:
  `routes/pi_remote.py:COMMAND_ERROR_STATUS` and, for parity,
  `piCommands.js:commandOutcome` + `Rejection`/`PiCommandTexts.kt`.
- Kind selection happens where the command is built (the route): refs present
  → kind `send_message_images`, args `{"text": text, "attachments": ids}`
  (empty text sent as `""`); no refs → kind `send_message`, args
  `{"text": text}` unchanged. Audit digest covers args, so it covers refs and
  count as R5 asks (`command_store.py:record`, no change needed).

### 3.5 Caps (Q3)

**Decision D3 (made): accept the issue's numbers — ≤ 8 images per message,
≤ 4 MiB per image (decoded, after the client's downscale), text cap unchanged
at 32 000.** Sanity-checked against measured and existing numbers:

- **Measured probes** (dashboard venv PIL). Plan-time probe: adversarial noise
  at 1568 px / q85 → 1.14 MB. Re-run at decision time (2026-12-04, labeled
  probe) with full per-pixel RGB noise — more adversarial, since chroma is
  also incompressible: **1.77 MiB**; photo-like synthetic 0.31 MiB. Either
  number leaves 4 MiB ≥ 2.3× headroom over the adversarial worst case, so the
  phone's post-downscale refuse-pick check is a backstop, not a common path.
- **Server**: 4 MiB decoded → ~5.4 MiB data-URL body, far under Flask's
  ~105 MB `MAX_CONTENT_LENGTH` (`chat/project_files.py:48`).
- **UDS fetch**: ≤ 8 × 4 MiB → ≤ ~43 MiB base64 response worst case, local
  socket, transient; request side trivially capped (§3.2).
- **Queue/audit/FIFO**: ids only — bytes (§3.1–3.2).
- **Context cost**: a 1568 px image is roughly 1–1.6k vision tokens on typical
  VLMs, so 8 images ≈ up to ~13k tokens — bounded and acceptable; worth one
  line in the F21 doc so users know why 9 images is refused.
- **Web parity consequence (must-design)**: the web composer does **not**
  downscale today (`ChatInput.jsx:addImageFile` — raw `FileReader`). A 4 MiB
  cap means the pi web attach flow needs a client-side downscale step
  (canvas → ≤ 1568 px → JPEG q85, mirroring `ImageConversion.kt`'s constants)
  before upload, or ordinary phone photos (3–8 MB raw) would hit
  `attachment_too_large`. R6 includes this step.
- Constants: `MAX_ATTACHMENTS_PER_MESSAGE = 8`, `MAX_ATTACHMENT_BYTES =
  4 * 1024 * 1024` — one owner each: the dashboard constants module for
  server-side truth; the phone reuses its existing pipeline constants and
  pre-checks decoded size against the same 4 MiB number (sent as a documented
  value, not imported across platforms); the extension enforces the ≤ 8 count
  on the command it receives (defensive; the dashboard already refused more).
- Upload rate cap (D5): uploads pass the existing `RateLimiter` under a
  per-session **upload** bucket of their own, so an 8-image staging burst does
  not eat the send budget of the same minute. Number is an implementation
  constant next to the limiter defaults (10/min is the message budget).

### 3.6 Storage — `pi_attachments` and its migration story

`schema.py` is the table owner (rule 6). New table appended to `SCHEMA_SQL`
(`CREATE TABLE IF NOT EXISTS` — that is the whole migration for existing DBs;
`store.py:_init_db` runs `SCHEMA_SQL` on every init, so an existing
`pi_remote.db` picks the table up at next boot with no ALTER and no
data migration):

```sql
CREATE TABLE IF NOT EXISTS pi_attachments (
    id         TEXT PRIMARY KEY,
    session_id TEXT NOT NULL,
    mime_type  TEXT NOT NULL,
    data       BLOB NOT NULL,
    size_bytes INTEGER NOT NULL,
    created_at INTEGER NOT NULL
);
```

`session_id` is what makes D5 work: it is the purge key for session delete and
the ownership key for the upload route's rate limit. It is recorded at upload
from the URL, not from the message.

- Bytes stored as **BLOB** (≤ 4 MiB each); the fetch endpoint base64-encodes
  on the way out (the UDS listener is JSON-only).
- New `pi_remote/attachment_store.py` (`AttachmentStore`: `insert`, `get`,
  `get_many`, `purge_expired`, `purge_for_session`),
  mirroring `CommandStore`/`PromptStore` size; `store.py` grows
  `self.attachments = AttachmentStore(self)` (store.py keeps "no SQL of its
  own" — the rule stated in the high-level plan's module table).
- No SQLite foreign-key constraint (the schema uses none); the link is the
  `session_id` column. **Correction made at decision time:** the earlier draft
  claimed references "live in `pi_commands` args" — false: `pi_commands`
  stores only `args_digest` (`command_store.py:record`, `schema.py`), so
  references are recoverable nowhere after enqueue. Purge keys on
  `pi_attachments.session_id` instead (§3.7).

### 3.7 Purge and expiry — the sweeper stays the only owner

`sweeper.py:StaleSweeper.sweep` already owns the first-sweep-then-hourly purge
block; the attachment rules join it (rule 9 — every resource has one owner):

1. **TTL (Decision D6, made: 24 h)**: attachments older than
   `ATTACHMENT_TTL_MS = 24 h` are deleted, referenced or not, in the sweeper's
   existing hourly block. The legitimate fetch window is seconds-to-minutes
   (commands are only enqueued for live instances — `client.py:send_command`
   returns `pi_session_offline` otherwise — and are delivered or 30
   s-redelivered immediately), so 24 h is generous even against
   staging-then-sending-later. A send whose ref expired gets the typed
   `attachment_not_found`; the user re-picks.
2. **Session delete** (F17-R5, mechanism corrected at decision time): the
   earlier draft purged "the attachments its session's `pi_commands` rows
   reference" — not implementable, `pi_commands` stores digests only. With
   D5's `session_id` column the rule is simply
   `DELETE FROM pi_attachments WHERE session_id = ?` inside
   `client.delete_session`, next to where it already drops that session's
   queued commands — immediate, not TTL-bound. Safe against a live extension's
   settle re-fetch because `delete_session` already refuses while the instance
   heartbeats (`pi_session_live`).
3. Unreferenced uploads are subsumed by (1); the TTL sweep stays a single
   `DELETE … WHERE created_at < ?`.

`pi_commands` rows keep their digests after an attachment is purged (the
digest covers ids, not bytes) — the audit trail survives expiry.

### 3.8 Extension behavior with images

- **New handler** for kind `send_message_images` (new module
  `pi-extension/src/send-message-images.ts`, keeps `send-message.ts` under the
  file-size rule and leaves the text handler's tests untouched):
  - validate: text optional (blank allowed when ≥ 1 image; non-blank ≤
    `MAX_SEND_TEXT` as today), `attachments` 1..8 ids;
  - fetch bytes via the injected `AttachmentPort`; fetch failure →
    `{ok: false, error: "attachment_fetch_failed"}`;
  - build content parts `[{type: "text", text}?, …images → {type: "image",
    data, mimeType}]` (text part omitted when blank);
  - terminal notify: `📱 [N images] <text80>` when images are present,
    `📱 <text80>` unchanged when not (R4's "never silent at the terminal");
  - idle → `send(parts, "turn")`; busy → `send(parts, "steer")` +
    `delivery.track(id, text, imageCount, now, attachmentIds)`.
- **`SendPort.send` widens** to `string | ContentPart[]`; the text-only path
  still passes a string, so `pi.sendUserMessage` is called with byte-identical
  arguments for every text-only command (the runtime adapter in
  `session-runtime.ts` is the only place that knows pi's types).
- **Delivery**: `Tracked` gains `attachmentIds: string[]` (default `[]`);
  `contentHash(text, imageCount)` matching is unchanged and already correct —
  `observe` gets `imageCount` from the mirrored `message_start`
  (`message-content.ts:userMessageContent` counts `type === "image"` parts).
  **Settle re-send** (`session-runtime.ts` `agent_settled` branch): for an
  entry with image ids, re-fetch via the same port and re-send the full parts;
  on re-fetch failure, `ctx.ui.notify` naming the command and skipping the
  re-send — visible, never a silent text-only re-send. Entries hold ids only,
  so the FIFO stays byte-free (§3.2).
- **Wire names**: `PATHS.attachments = "/v1/attachments"`, builder +
  `classifyResponse` handling in `protocol.ts`; the handler map in
  `session-runtime.ts` grows `send_message_images`.

**Verification gate (unknown, must be probed at implementation, R4):** that
pi's `input` mirror event carries `images` for a message sent via
`pi.sendUserMessage(parts)` from an extension, and that the user
`message_start` content carries `type: "image"` parts — both are typed in
pi's `types.ts` (`images?: ImageContent[]` at :967; content unions), but
"the field is accepted" is not proof the runtime populates it for this call
shape. The R4 end-to-end acceptance (device or fixture) is where this is
settled; if the mirror drops the count, `image_count` would read 0 and the
delivery FIFO would mismatch — the plan treats this as the first integration
gate, not a surprise at the end.

### 3.9 Android design (R1–R4)

Lands after the endpoints exist (R-A). Reuses the F14 pipeline wholesale:

- **Pipeline**: `AttachmentImporter.import(uri)` → data URL (already downscales
  to 1568 px / q85). Post-import pre-check: decoded size > 4 MiB → refuse the
  pick with a notice (R3; near-impossible per §3.5, but never silent). Cap
  check at pick time: staged count ≥ 8 → refuse with notice.
- **State**: `PiComposerState` (`PiSessionViewModel.kt`) grows a staged-image
  list — each entry `{dataUrl, state: uploading|ready|failed}` — session-screen
  state like today's draft: cleared on `Done`/`Pending`, kept on rejection
  (R2's outcome handling is unchanged), not persisted across process death.
  Upload fires at pick time; the chip shows pending until its upload returns.
- **Send gating**: enabled when (text non-blank OR ≥ 1 ready image) AND no
  upload pending AND not already sending (R2: "a message never goes out
  missing an image the user can see"). Body: `{text, attachments}` via
  `PiCommandsRepository.send` (DTO grows; same `/messages` endpoint — the
  server picks the kind, §3.4).
- **UI**: attach button + chip row in `PiComposer.kt` (168 lines today — the
  chip row lands in a new `PiAttachmentChips.kt` to stay under the 200-line
  rule), existing visual language (`colors`, chip styles per the issue).
  Ended session keeps the read-only line, no attach control (unchanged
  branch, `PiComposer.kt` `!live`).
- **Entries**: photo picker (`PickVisualMedia`) and camera (TakePhoto
  contract) both land as URIs through `AttachmentImporter`; share-intake
  (F14, `feature/share/`) stages an image into the open session composer —
  the pi session screen consumes the pending share the way
  `SharedDraftStore`/`AttachmentStaging` do for chat, but into session-screen
  state rather than a conversation. This is the only genuinely new wiring; the
  fixture-server attachment scenario (issue ground rules) drives its states
  deterministically.
- **Typed errors**: new codes `invalid_attachments`, `attachment_not_found`,
  upload codes `invalid_attachment` / `attachment_too_large` / `invalid_body`
  map into the existing `Rejection` model — recommendation: extend the enum
  (`INVALID_ATTACHMENTS`, `ATTACHMENT_TOO_LARGE`) with lines in
  `PiCommandTexts.kt` and `piCommands.js` (web parity), rather than folding
  into `OTHER` (the issue allows either; named codes keep the notices
  specific and mirror the server's typed contract).
- **Transcript**: no change expected — `PiTranscript.kt:65` already reads
  `image_count`, `PiItemViews.kt:48` renders the footer; acceptance verifies
  the **image-only** bubble (empty text) renders live and after checkpoint
  restore (§3.8 gate).

### 3.10 Web design (R6, same phase or first)

> **Deprioritized by the owner (2026-12-04):** the web composer is cut from
> this round. The backend plumbing (phases 1–3) is accepted and ready if the
> web composer is reinstated; the in-progress web work was stashed, never
> gated or committed.

`PiComposer.jsx`: file input (`accept="image/*"`, multiple) + drag/paste
optional-but-consistent-with-chat; per file: **downscale via canvas to ≤ 1568 px,
JPEG q85** (§3.5 — required to meet the cap), upload to
`POST /api/pi/sessions/<session_id>/attachments` (D5), chip with
pending/ready/failed state; send gated
on no-pending like the phone; `PiPage.jsx:handleSend(text, ids)`;
`piCommands.js:commandOutcome` grows the new codes in lockstep with the
Android mapping. `PiComposer.test.jsx` covers the chip states.

---

## 4. Implementation sequence

Phase order honors R-A (backend first) and R-B (web same phase or first; it
is placed before the phone here). Each phase is independently mergeable; no
phase depends on a later phase's schema, helper or capability source.

| Phase | Requirements | Files and symbols (owners) | Behavior | Depends on | Acceptance |
|---|---|---|---|---|---|
| **1. Dashboard ingest** | R5 (storage/API/purge/audit) | `pi_remote/schema.py` (table), new `pi_remote/attachment_store.py`, `pi_remote/store.py` (wire), `pi_remote/api_json.py` (`parse_message_body` grows; caps constants), `pi_remote/client.py` (`SUPPORTED_COMMANDS`, ref existence check, `delete_session` purge), `routes/pi_remote.py` (`POST /api/pi/sessions/<session_id>/attachments`; messages route kind selection; `COMMAND_ERROR_STATUS`), `pi_remote/sweeper.py` (TTL purge in the hourly block) | Upload → id; image-bearing message → `send_message_images` queued with ids; old-extension path typed-errors via existing `unsupported_command`; text-only byte-identical | — | `tests/test_pi_remote_store.py`, `test_pi_remote_api_json.py`, `test_pi_remote_routes.py`, `test_pi_remote_client.py`, `test_pi_remote_sweeper.py` cases below |
| **2. UDS fetch path + fixtures** | R5 (delivery) | `pi_remote/contract.py` (`PATHS`, parser, `unknown_attachment`), new parser in `pi_remote/commands.py` or `frames.py` home chosen at impl (one owner), `pi_remote/handler.py` (route), `pi_remote/listener.py` (request cap on the new path), `pi-extension/src/protocol.ts` (path/builder/classify), `pi-extension/test/fake-server.ts` + `test/contract/` fixtures | `POST /v1/attachments` fetch by ids, liveness-checked; golden fixtures run on both sides (`test_pi_remote_fixtures.py`, `commands-contract.test.ts`) | Phase 1 (store to serve) | fixture cases: ok fetch, unknown id, missing liveness, > 8 ids; extension + dashboard suites green |
| **3. Extension send** | R4 (extension half), R5 (delivery FIFO, compat) | new `pi-extension/src/send-message-images.ts`, `send-message.ts` (untouched handler), `delivery.ts` (`attachmentIds` on `Tracked`, settle re-fetch data), `session-runtime.ts` (handler map, `SendPort.send` widening, settle branch), new attachment-port module over `transport.ts`, `pi-extension/test/send-message-images.test.ts`, `test/delivery.test.ts`, `test/session-runtime.test.ts`; `package.json` version bump | Images reach `pi.sendUserMessage(parts)`; busy sends tracked with real image count; settle re-sends with re-fetched bytes; fetch failure typed | Phases 1–2 | `npm test` green incl. new fixtures; old-kind `send_message` tests unchanged |
| **4. Web composer — deprioritized (owner, 2026-12-04: cut from this round; backend plumbing accepted and ready if reinstated)** | R6 | `frontend/src/components/pi/PiComposer.jsx`, `PiAttachmentChips` (new if > 200 lines), `PiPage.jsx`, `utils/piCommands.js` (+ test), shared downscale helper (new small module; constants mirror `ImageConversion.kt`) | Web attach → upload → chips → send with ids | Phases 1–2 | `PiComposer.test.jsx` + `piCommands.test.js` |
| **5. Android — in review (PR #515, 2026-12-05; request-changes findings fixed same day):** live device E2E on a real model carried R1–R4 (photo pick → upload → image-only send → `send_message_images` `ok=1` → mirrored `image_count` → `+N images` bubble live and after cold restart); the camera leg, device cap refusals and the device share-intake leg are left open and named in `android/docs/F21-pi-attachments.md` | R1–R4 | `Endpoints.kt` (`PI_ATTACHMENTS`), `data/dto/PiCommandDto.kt`, `data/PiCommandsRepository.kt`, new `data/PiAttachmentsRepository.kt`, `feature/pi/PiSessionViewModel.kt` (staging + gating), `feature/pi/PiComposer.kt` + new `PiAttachmentChips.kt`, share-intake wiring (`feature/share/` + session screen), `Rejection`/`PiCommandTexts.kt`; `android/docs/F21-pi-attachments.md` + `Plan_TOC.md` row + §5 endpoint table | Full phone flow | Phases 1–3 (endpoints + delivery live) | unit tests + fixture-server attachment scenario; device or fixture E2E per R4 |

**Rollout**: merge order 1 → 2 → 3 → 4 → 5, each a PR from fresh `main`
(`feat/issue-512-pi-attachments-*`, branch created before first edit, per the
issue). Dashboard-first is safe by construction: an image-bearing send against
an old extension typed-errors (phase 3 not yet deployed → same path), and
text-only traffic never changes behavior at any point. Extension deploy is a
symlink the owner controls; the dashboard tolerates old and new extensions
simultaneously (kinds are additive). No service restarts as part of this plan;
the `llm-dock.service` restart that activates the dashboard changes is
owner-only work at merge time.

**Rollback**: phases 1–3 are additive (new table, new path, new kind); rolling
back the dashboard leaves orphan `pi_attachments` rows, reclaimed by the
sweeper TTL only if a newer build re-runs it — noted, harmless (≤ 4 MiB each,
local disk). No destructive migration exists at any step.

---

## 5. Verification — requirement-to-test mapping

**Checks actually run for this plan** (hermetic, read-only):

| Command | Result |
|---|---|
| `dashboard: pytest tests/test_pi_remote_api_json.py tests/test_pi_remote_command_queue.py tests/test_pi_remote_sweeper.py` | 25 passed — baseline green for the modules phase 1 edits |
| `pi-extension: node --experimental-strip-types --test test/send-message.test.ts test/delivery.test.ts test/commands.test.ts` | 0 failures — baseline green for the modules phase 3 edits |
| PIL size probe at 1568 px / q85 (noise 1.14 MB, photo-like 0.85 MB) | informs §3.5 caps |

Everything below is **proposed**, not run:

| Req | Test (location) | Setup → action → observable |
|---|---|---|
| R5 upload | `test_pi_remote_routes.py`: upload 200 → `{id}`; non-object → `invalid_body`; bad data URL / bad mime → `invalid_attachment`; > 4 MiB decoded → `attachment_too_large`; unknown session → `unknown_session`; unauthed → 401 | post to `/api/pi/sessions/<s>/attachments` with fake supervisor client |
| R5 text-only unchanged | existing `test_messages_invalid_text_is_400` + a new byte-identity case: `{text}` body enqueues kind `send_message`, args `{"text": …}` exactly as today | fake client asserts `command_calls` |
| R3 message caps | `{text, attachments: 9 ids}` → `invalid_attachments`; unknown id → `attachment_not_found`; `attachments: []` → text-only path | routes + client tests |
| R5 audit | image-bearing command's `pi_commands.args_digest` covers the id list; old-extension `unsupported_command` result completes the row `ok = 0` | client/store test driving `send_command` + `_command_results` |
| R5 purge | session delete purges the session's attachments (`session_id` keyed); sweeper hourly block deletes TTL-expired rows (fake clock); upload rate bucket refuses a burst | `test_pi_remote_sweeper.py`, `test_pi_remote_client.py` |
| R5 UDS fetch | fixture cases in `test/contract/` (ok, `unknown_attachment`, `unknown_session`, > 8 ids) run through `fake-server.ts` **and** `test_pi_remote_fixtures.py`; listener rejects an over-cap fetch request without reading | both suites, same files |
| R4 extension | `send-message-images.test.ts`: image-only valid; blank text with images valid; over-8 ids `invalid_args`; fetch failure → `attachment_fetch_failed`; busy send tracks `imageCount` + ids; notify line `📱 [N images] …`; idle send passes parts with `expandPromptTemplates: false` | fake `SendPort` + fake attachment port (injected, rule 12) |
| R4 delivery | `delivery.test.ts`: entries carry ids; settle returns them; `contentHash(text, imageCount)` consumption unchanged | pure unit tests |
| R4 mirror/gate | integration: a pi session receiving parts answers referencing the image; mirrored `user_message` shows `image_count` + `origin: "extension"`; same bubble after checkpoint restore; **the §3.8 probe runs first** | device or fixture; issue's R4 acceptance |
| R1/R2 Android | ViewModel unit tests: pick → chip uploading → ready; pick over cap refused, draft intact; send blocked while pending; image-only send posts `{text: "", attachments}`; `Done` clears chips + draft, rejection keeps both; ended session no composer | `PiSessionViewModelTest` + composer compose tests with testTags |
| R6 web | `PiComposer.test.jsx`: chips pending/ready/failed, send gating, downscale helper unit-tested (constants match phone) | vitest |
| R3 typed notices | `piCommands.test.js` + `PiCommandTextsTest`: every new server code maps to a named notice, no raw dumps | unit tests both sides |

Gate commands (issue): `cd pi-extension && npm test`;
`cd dashboard && pytest tests/test_pi_remote_*.py`;
`cd android/src && JAVA_HOME=/opt/android-studio/jbr ./gradlew :app:testDebugUnitTest assembleDebug`.

---

## 6. Rollout and risks

- **Enablement**: none — the feature is inert until a client uploads; the
  endpoint requires an authenticated caller like every `/api/pi` route.
- **Risk: the §3.8 mirror gate.** If pi's `input` event does not carry
  `images` for extension-sent messages, `image_count` mirrors 0 and delivery
  FIFO matching degrades (busy sends would never confirm → settle re-sends).
  Mitigation: it is the first integration gate of phase 3/5, with a defined
  fallback (track by `contentHash(text, imageCount)` where `imageCount` comes
  from the delivered message, which `message-content.ts` already counts
  independently of the input event) — but the owner should know the fallback
  changes nothing on the wire, only the confirm source.
- **Risk: web uploads without downscale** would trip the 4 MiB cap on ordinary
  phone photos — phase 4's downscale step is required, not polish (§3.5).
- **Risk: upload flooding** — resolved by D5 (session-scoped upload path +
  the existing per-session limiter); the residual is the upload-bucket number,
  an implementation constant.
- **Exclusions honored**: no bytes in the mirror, no protocol bump, no
  terminal UI beyond the notify line, no cross-process attachment persistence,
  no F24 work.
- **Open owner decisions**: none — all six decided 2026-12-04, record below.

---

## Decisions record (made 2026-12-04, owner-delegated to the planning agent)

Each decision was verified against the code at `e50f8a1` before being made;
the probes cited are labeled and were re-run read-only at decision time.

| # | Decision | Rationale (verified) | Deviation |
|---|---|---|---|
| **D1** | Upload shape: upload → `{id}` → references in the message body (§3.1). Chat-style inline data URLs rejected. | The command path is an in-memory relay: `QueuedCommand.args` is held in the queue, re-serialized per poll and per 30 s redelivery (`command_queue.py:_available`), and digested for audit (`command_store.py:record`). Inline bytes would put up to ~43 MiB into all three; chat's inline shape works only because its consumer is a durable `images_json` column. | Path changed by D5. |
| **D2** | Extension fetches bytes over a UDS endpoint; command payloads carry ids only (§3.2). Inline-in-payload rejected. | The listener caps only the `/v1/events` request body (`listener.py:_handle`); the queue re-emits a command on every 30 s redelivery; the settle re-send needs the bytes again and `delivery.ts`'s FIFO is unbounded; `transport.ts:postJson` has no local size limit. Inline → queue bloat + per-redelivery re-emission + a GB-scale FIFO worst case. Fetch → transient ≤ ~43 MiB on a local socket, plus a request-side `Content-Length` cap on the new path. | None. |
| **D3** | Caps: ≤ 8 images/message, ≤ 4 MiB/image decoded, text cap 32 000 (§3.5). | Probe re-run at decision time: 1568² full-RGB noise q85 = **1.77 MiB** adversarial worst case (plan-time probe said 1.14 MB; both under cap), photo-like 0.31 MiB. 4 MiB ≥ 2.3× the adversarial worst. Verified consequence: the web composer must downscale before upload (`ChatInput.jsx:addImageFile` is raw `FileReader`) — R6 includes the step. | None. |
| **D4** | Separate command kind `send_message_images`; `send_message` stays text-only and byte-identical (§3.3). | Verified: `send-message.ts` validates `args.text` only and ignores other fields — an old extension handed `{text, attachments}` would send text-only and answer `ok: true`, the silent degradation R5 forbids. `commands.ts:dispatch` answers unknown kinds with typed `unsupported_command`, and the result completes the audit row `ok = 0` — both acceptance criteria (typed error **and** audit row) fall out of existing machinery; capability-in-`hello` gating produces no audit row. | **Yes** — the issue's ingest wording ("the `send_message` body grows from `{text}`") is superseded: image-bearing sends use a new kind. Text-only traffic is byte-identical. |
| **D5** | Session-scoped uploads: `POST /api/pi/sessions/<session_id>/attachments`; `pi_attachments.session_id`; uploads pass the existing per-session `RateLimiter` under their own upload bucket (§3.1, §3.5, §3.6). | Decisive new evidence: `pi_commands` stores **only `args_digest`** (`command_store.py:record`; no args column in `schema.py`), so the plan's session-delete purge premise ("references live in `pi_commands` args") is false — R5's "session delete purges its attachments" is unimplementable without a stored session link. Cost check: both composers live on the session screen, so scoping costs no client; the URL keys on `session_id` only (not `instance_id`) so a pi restart does not strand staged uploads; `delete_session` already refuses while the instance is live, so the immediate purge cannot orphan a settle re-fetch. R3's "uploads count against the per-session rate limit" is met in substance: the same limiter, per session, own bucket (a shared bucket would let an 8-image staging burst eat 8 of the 10/min send budget). | **Yes** — the issue's literal acceptance path `POST /api/pi/attachments` becomes session-scoped. |
| **D6** | TTL 24 h via the sweeper's hourly block, referenced or not; session delete purges the session's attachments immediately via the `session_id` column (§3.7). | The fetch window is seconds-to-minutes (commands enqueue only for live instances; 30 s redelivery), so 24 h is generous; expiry surfaces as typed `attachment_not_found` → re-pick. Immediate purge on delete is safe (refusal while live) and now trivial with D5's column; audit digests survive purge because they cover ids, not bytes. Sweep stays one `DELETE … WHERE created_at < ?` + one keyed delete. | Mechanism corrected vs the plan draft (purge keys on `pi_attachments.session_id`, not on `pi_commands` references, which do not exist). |

§1's R5 restatement of the issue is superseded on the two deviated points
(D4 kind, D5 path); every other section conforms as annotated.

---

## 7. Readiness

**Verdict: Ready for implementation.** All six decisions are made (record
above, 2026-12-04) and none changes the phase structure. The two deviations
from the issue's literal wording — the D4 kind split and the D5 session-scoped
upload path — each exist to satisfy one of the issue's own acceptance
criteria, and the issue body has been updated to record them. The only true
unknown (§3.8 mirror gate) is an ordered, first-gate probe with a stated
fallback, not an unresolved design decision.
