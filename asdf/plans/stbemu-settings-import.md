# Import profiles from StbEmu (mirror device identity)

Status: plan + research complete; **design confidence 78/100 — below the
≥90 implementation gate.** The blocker is one unknown only a sample file
can resolve: the backup file's JSON schema is undocumented (see
Research). Implementation is authorized only after Karan provides a
sample export (exact steps at the end) and the parser section is revised
against it. The adjacent classification fix (§7a) is independent,
confidence 95, and may ship first on its own branch.

Karan's proposal (2026-12-22): *"If we mirror credentials from stbemu
our player must not cause device record conflict in the backend. What
if we export settings from stbemu app? And our app picks it up. Can we
design a feature like that?"* Follow-up, same evening, looking at his
StbEmu: *"It has save settings and profiles button."* — the export entry
point exists in his version.

**Ground-truth update (Karan, 2026-12-22, later same evening):** his
install differs from the researched variant. When he saves a new
profile, StbEmu shows an info message: `Backup file
/storage/emulated/0/stbemu.backup-<date>.zip` — a **ZIP archive at the
shared-storage root** (`/storage/emulated/0/`), named
`stbemu.backup-<date>.zip`, not the timestamped `.json` in Download
the forum report described. The save also appears to trigger **on
profile save**, not only via an explicit backup action — so a fresh
backup likely already exists on his device with no explicit export
step. Both variants are now designed for (see Research §1, §4,
Parser); which one a given install produces presumably depends on
StbEmu version.

## Why: the identity-binding problem this solves

The Nov 30 failover TV check failed on the player's media-exhaustion
screen ("Retry or choose another") with no switch toast. The read-only
investigation that followed established:

- 777tv profiles already carry `serialNumber`, `deviceId`, `deviceId2`,
  `signature` end-to-end (model, store, ProviderForm "Device identity"
  section, sent in `get_profile` when non-blank) — but they default
  blank. Bulk import sets URL + MAC only; nothing generates identity.
  So 777tv presents **MAC only**.
- Karan's StbEmu presents **MAC + serial + device_id** ("Send device
  ID" checked, serial set).
- The portal's own client JS shows a real MAG always presents all of
  them. Whether a given provider *binds* the account/stream to the
  full identity is server-side and unverifiable from here, but it is
  the leading hypothesis: two apps look like two devices sharing one
  MAC, the stream slot belongs to StbEmu's identity, media fetches are
  rejected, no auth-class error is ever raised, and the yield-on-theft
  ladder never fires.

Mirroring StbEmu's exact identity into 777tv makes the backend see
**one device record** regardless of which app is in front. The ladder
then operates on the simple one-token model it was designed for. This
feature is the population path for identity fields that already exist;
the plumbing is done, the data is missing.

## Research findings

### 1. StbEmu export exists — two observed variants (Download JSON, storage-root ZIP)

- StbEmu has a **Save/restore settings** function (in Karan's version
  labeled "Save settings and profiles"). Setup guides describe it as
  part of the standard profile workflow, alongside a "Restore setting"
  action on the welcome/configuration screens.
- The backup lands in the device's **Download folder** with a
  timestamped JSON name. A 2021 forum report from StbEmu v2.0 shows the
  app announcing `Backup file
  /storage/emulated/0/download/stbemu.back<timestamp>.json`. An old
  changelog (v1.2.5 era) already records "Changed default path to store
  and restore app backups to Downloads".
- **Format: JSON, schema undocumented.** No public documentation of the
  keys/structure was found — not on the developer's docs site
  (docs.stbemu.com, covering 2.0.25+), not in forums. The file is
  plain, unencrypted JSON (see Companion evidence below).
- **Second variant, confirmed on Karan's install (2026-12-22):** saving
  a profile shows `Backup file
  /storage/emulated/0/stbemu.backup-<date>.zip` — a ZIP archive at the
  shared-storage **root**, written on profile save without an explicit
  backup action. Expectation (unconfirmed until a sample is inspected):
  the same JSON payload inside the zip. Acquisition and parsing must
  handle both variants; neither may be assumed from version alone.
- **Android 11+ caveat (developer's own FAQ):** backup/restore "only
  works properly on Android 10 and older"; since Android 11 apps are
  confined to their own folders, the storage permission path "doesn't
  work on some Android TV devices and some Set-Top-Boxes and it won't
  be fixed". A v2.0.2 changelog entry says save/restore was fixed on
  *some* Android 11+ devices. Practical reading: on a device where
  StbEmu's save button works at all (Karan's does — he can see it),
  the file exists in shared storage (Download or storage root, per
  variant); on some devices the save itself may fail, and no import design can fix that side.
- **Free vs Pro:** the developer describes ad removal as the main Pro
  difference; the free edition's own listing FAQ discusses the backup
  feature, so backup appears to exist in both. Confidence: medium —
  the sample step will confirm on Karan's actual install.

### 2. StbEmu Companion corroborates contents (and is a second source)

The developer's newer **StbEmu Companion** phone app (works with
StbEmu 2.0.25+, same-LAN pairing) can browse/copy/transfer profiles and
"import, export and share compatible JSON backup files". Its privacy
policy (stbemu.com) states profiles/backups can contain **portal URLs,
usernames, passwords, MAC addresses, serial numbers, and other
configured identifiers**, and that exported JSON backups "are not
automatically redacted or password-encrypted". Two consequences:

- The backup almost certainly contains every field we need to mirror:
  portal URL, MAC, serial, device identifiers, profile name, and
  likely STB model and any portal username/password.
- The backup file is a **credential file**. The import UX and the
  sample-file step must treat it that way (warn, never log, never
  commit, synthetic fixtures only).

Companion is also an alternate acquisition path: download the backup to
a phone, then get the file to the TV (see §4 ranking) — but it adds an
app install and pairing, so it is a fallback, not the primary path.

### 3. Alternatives assessed

| Path | Verdict |
|---|---|
| Manual copy into existing "Device identity" fields | Works today; zero build. Weak discoverability: fields say "(optional)" with no hint a portal may bind identity, and matching StbEmu is tribal knowledge. Keep as the always-available fallback; improve labeling/guidance (§5). |
| QR code shown by StbEmu | No evidence StbEmu displays a profile QR. Not available. |
| Read StbEmu's app data directory directly | Impossible without root: Android sandboxing isolates `/data/data/<stbemu package>` from other apps on the same device. Not viable on Android TV/Fire TV. |
| ADB pull of the backup file | Works (the file is in shared storage) but power-user only. Documented for Karan's sample step, not a user feature. |
| StbEmu "Share profile" | Feature lists mention sharing profiles, but no public documentation of what it emits (intent payload? file? text?). Unknown; the sample step can check what Share does on Karan's install. Do not design against it blind. |
| Paste the backup JSON as text | 777tv already has a multiline paste field (bulk import). But getting a file's text onto a TV clipboard is itself the hard part for 50s–60s users. Viable only as a tertiary path (e.g. phone-keyboard apps); the parser can accept pasted JSON for free once it exists. |

### 4. Android TV acquisition constraints (the real design problem)

777tv currently declares only INTERNET / ACCESS_NETWORK_STATE /
WAKE_LOCK — no storage permission, no file-picker code. targetSdk 36,
minSdk 24. Getting a file another app wrote into shared storage (Download
folder or storage root, per variant), on
TV hardware, in few plain steps:

- **Direct shared-storage scan** (Download folder + storage root)
  needs a storage grant. Legacy
  `READ_EXTERNAL_STORAGE` still works on older Android/Fire OS
  (declare with `maxSdkVersion`); on Android 11+ scoped storage it
  progressively stops granting other apps' non-media files, and by
  Android 13+ it is effectively dead for this. `MANAGE_EXTERNAL_STORAGE`
  (all-files access) would work but is a heavy, scary grant with a
  settings detour that some TV builds don't even expose. MediaStore's
  Downloads collection generally only surfaces files the querying app
  itself created.
- **SAF picker (`ACTION_OPEN_DOCUMENT`)** is the platform-blessed path
  and needs no permission — but many Android TV / Google TV builds
  ship without a usable system document picker, so the intent may
  resolve to nothing or a stub. Must feature-detect and degrade
  gracefully, never dead-end.
- **LAN upload from a phone** needs no storage permission and no
  picker: 777tv runs a one-shot temporary HTTP server, shows a short
  address + PIN (and optionally a QR code *we* render), the user opens
  it on their phone and uploads the backup file. Works everywhere, but
  it is the most code (server, PIN, timeout, one-shot semantics) and
  assumes the file can reach the phone first (Companion download, USB,
  or a file-manager share from the TV).
- **USB drive**: user copies the backup to USB with a file manager,
  plugs it into the TV — still needs picker/scan access to read it.

Ranking for our users (50s–60s, remote-only, plain language):

1. **"Find my StbEmu backup on this TV"** — one button; the app looks
   in **both** known locations — the Download folder for
   `stbemu.back*.json` and the shared-storage root for
   `stbemu.backup-*.zip` — and takes the **newest by timestamp**
   across both (legacy storage permission requested in context where
   the OS still honors it), and/or offers the system picker where one
   exists. On installs that back up on profile save, the file is
   likely already there; the explainer's prerequisite step may be a
   no-op. Zero file handling by the user in the common case — StbEmu and 777tv are on
   the same device, which is exactly Karan's setup.
2. **Phone upload (LAN + PIN)** — the universal fallback when (1) is
   blocked by the OS. More steps, but every step is plain.
3. **Paste backup text** — free once the parser exists; tertiary.
4. **Manual copy guidance** — always available; improved labels.

Phase 1 ships (1) + (3) + (4). Phase 2 (LAN upload) only if TV checks
show (1) failing on real hardware — decision point, not assumed.

## Design

### Entry point and flow

- New **"Import from StbEmu"** section in the provider setup area,
  alongside "Import multiple accounts" (Add flow), and reachable from
  Manage Profiles. Plain-language explainer, two sentences: what it
  does ("Copies your portal and device identity from StbEmu so both
  apps look like the same box to your provider") and the one
  prerequisite ("StbEmu saves a backup when you save a profile; if
  none is found, tap Save settings and profiles in StbEmu first").
- Flow: **Find backup → Preview → Import → Report.** The preview lists
  every profile found in the backup with its outcome before anything
  is written:
  - `New profile — <name> (<hostname>)`
  - `Update existing profile — <name> (device identity will be copied from StbEmu)`
  - `Can't import — <plain reason>` (missing portal URL/MAC, invalid)
  One **Import** button applies all importable rows; per-row
  checkboxes are deliberately omitted in v1 (fewer decisions; the
  preview is the confirmation). Report after: counts of added/updated/
  skipped, naming profiles. No network calls during import (same rule
  as bulk import); Test connection remains the user's next step.
- Error messages are plain and specific: "No StbEmu backup found in
  this TV. In StbEmu, save a profile or tap Save settings and
  profiles, then try again." / "That file doesn't look like a
  StbEmu backup." / "This backup has no profiles with a portal address and MAC."

### Parser (pure, sample-gated)

- New pure `StbEmuImport.kt`: `parseStbEmuBackup(text: String):
  StbEmuImportResult` — no Android dependencies, JVM-testable like
  `BulkImport.kt`. Defensive by construction: file-size cap (2 MB),
  profile-count cap (100), unknown keys ignored, every extracted
  profile run through the existing `validatedPortal` gate before it
  can become a Provider.
- **ZIP variant:** when the acquired file is `stbemu.backup-*.zip`, it
  is unzipped **in memory only**: entries are enumerated and read as
  bytes, never written to disk by name (path-traversal-safe by
  construction — entry names are data, not paths). Caps against zip
  bombs: archive size cap, entry-count cap, and per-entry/total
  uncompressed-size caps enforced while reading (abort on exceed, do
  not trust declared sizes). Which entry holds the profile payload
  (expectation: a JSON entry, unconfirmed) is determined from the
  sample; non-payload entries are ignored. The extracted JSON then
  feeds the same `parseStbEmuBackup` path as the Download variant.
- **The exact key names are TBD until the sample file is inspected.**
  The parser is designed around a field-mapping table (below) whose
  left column is filled in from the sample; candidate keys from
  StbEmu's own UI vocabulary (portal URL, MAC, serial number, device
  ID, STB model) are hypotheses, not facts. Tolerant extraction:
  accept the profiles collection wherever the sample shows it lives;
  accept string values only; trim; treat empty as absent.
- A backup may contain app-wide settings and non-Stalker data: import
  **profiles only**, ignore everything else. Profiles whose portal URL
  or MAC is missing/invalid are reported as skipped, never guessed.

### Field mapping (right column exists today; left column from sample)

| StbEmu backup (TBD keys) | 777tv `Provider` |
|---|---|
| profile name | `name` (fallback: bulk-import auto-naming `<hostname> · <last MAC octet>`) |
| portal URL | `url` (verbatim; scheme/port/path preserved) |
| MAC address | `mac` (canonicalized to colon form like bulk import) |
| serial number | `serialNumber` |
| device ID | `deviceId` |
| device ID 2 (if present) | `deviceId2` |
| signature (if present) | `signature` |
| STB model (e.g. MAG250/MAG322) | `stbType` (validated against the existing model regex; unrecognized → keep default) |
| portal username/password (if present) | `username` / `password` |
| hardware version (if present) | `hwVersion` / `hwVersion2` if the sample distinguishes them |

Anything in the backup with no counterpart (resolution, player
choices, keymaps, network settings) is ignored by design.

### Duplicate behavior: update identity in place (recommended)

The duplicate guard (`duplicateAccount`: same hostname group key +
same normalized MAC) is exactly the mirror case: the user already has
this account in 777tv, quite possibly with blank identity — that is
the Nov 30 setup. Rejecting the import as a duplicate would defeat
the feature. Recommendation:

- **Match (host + MAC) → update the existing profile in place.** Same
  profile `id`, so current-profile state, per-group active account,
  favorites, hidden categories, and usage stats are all preserved.
  Identity fields (`serialNumber`, `deviceId`, `deviceId2`,
  `signature`, `stbType`, and username/password if present in the
  backup) are overwritten with the mirrored values; `name` is kept
  unless blank; `url` is kept (same host by construction; the stored
  spelling may differ in scheme/port/path and the working one wins).
- If the existing identity is non-blank and *differs* from the backup,
  the preview says so plainly ("device identity will change to match
  StbEmu") — mirroring is the point, but never silently.
- **No match → new profile**, joining its hostname group like any
  other account. Importing never changes the current profile or a
  group's active account (except the existing first-profile bootstrap
  when the app has no profiles at all).
- **Sibling accounts mirror independently.** Two StbEmu profiles on
  the same host with different MACs import as two 777tv accounts in
  one host group, each carrying its own identity — the failover pool
  then consists of accounts that each look like the one device record
  StbEmu presents for them. This is the desired end state.
- The duplicate guard itself is unchanged for manual add/edit and bulk
  import. Import-from-StbEmu is the one sanctioned update path, and it
  is preview-gated.

### Security

- The backup is the user's own credential file. 777tv reads only the
  file the user asked it to find/pick/upload, keeps **no copy** of the
  raw backup, logs **nothing** from its contents, and stores imported
  values exactly like manually entered profiles (existing Store).
- The explainer warns once, plainly: "A StbEmu backup contains your
  portal and device details. Only import a backup you made yourself."
- **Fixtures are synthetic.** Tests use invented hosts
  (`portal.example`), MACs, serials, and device IDs in the sample's
  *shape* only. The sample file itself is never committed, never
  pasted into the plan, and its values never appear in tests, logs, or
  commit messages (always-on secrets rule).
- LAN upload (if built in phase 2): one-shot, PIN-gated, short
  timeout, bound only while the import screen is open, plain HTTP on
  the home network with the PIN as the only credential — documented
  honestly in the UI ("only do this on your home Wi-Fi").

### What does not change

MAC randomizer, bulk paste import, hostname grouping, duplicate guard
(outside the sanctioned update path), failover ladder, yield-on-theft,
sticky state, per-group favorites/categories. Import is a population
path for profiles, nothing more.

## Adjacent fixes from the investigation (sequencing)

### (a) Classification gap — ship first, independent (confidence 95)

`authenticate()` throws a plain `UserMessage` when `get_profile`
returns `status != 0` or `blocked != 0`
("The portal rejected this account or device…"). `stalkerOp` only
attempts siblings on auth-class exceptions, so a profile-level
rejection — precisely the signal selection exists for — bypasses the
ladder entirely. Fix: make it auth-class with **denial semantics**
(re-authentication cannot fix a rejected account/device; a sibling may
serve), following the existing `PortalDeniedException` precedent of a
byte-identical user-facing message. Small, testable with the existing
FakePortal harness, no dependency on the import feature or the sample
file. **Recommendation: its own branch, ship before or alongside
import phase 1.** One decision for Karan: denial class (immediate
selection + failure stamp/cooldown) vs auth-failed class — denial is
recommended; the stamp is correct because the account really did fail.

### (b) Identity auto-generation — defer pending decision (confidence 60)

For profiles created without StbEmu to mirror (bulk import, manual
add, MAC randomizer): generate a stable per-profile serial +
device_id when blank, persisted so identity survives restarts, and
make the MAC randomizer generate identity as one unit (fresh MAC +
fresh serial/device_id together, never a Franken-identity). Open
problems: MAG serial/device_id *format* has no ground-truth source in
the portal JS (they are opaque firmware values), so generated values
are plausible-looking inventions; and if a portal binds identity on
first sight, a generated identity that later disagrees with StbEmu's
recreates the two-device problem until an import overwrites it.
Sequencing: **after** import ships (import is the cure for the known
case; generation is a prophylactic for unknown ones). Decisions for
Karan: generate vs leave blank; backfill existing blank profiles on
upgrade or only new ones; whether bulk-imported accounts get generated
identity immediately.

## Confidence by part

| Part | Confidence | Basis |
|---|---|---|
| Export exists on Karan's install (storage-root ZIP, on profile save) | 95 | Directly observed by Karan 2026-12-22 (info message with path) |
| Download-JSON variant on other installs | 85 | Forum filename report + changelog + Companion JSON evidence |
| Backup contains portal/MAC/serial/device IDs | 85 | Companion privacy policy field list |
| Exact payload schema / key names (incl. ZIP entry layout) | 40 | Undocumented; sample file required — ZIP-inside-JSON is expectation, unconfirmed |
| Same-device shared-storage scan works on Karan's hardware | 70 | StbEmu writes the backup there (observed); read-side grant varies by OS version |
| Parser + mapping + update-in-place design | 90 | Mirrors bulk-import architecture; all target fields exist |
| Preview/report UX for 50s–60s users | 85 | Follows grouped-profiles/plain-language precedent |
| Classification fix (a) | 95 | Code-read; existing exception-class precedent |
| Identity auto-generation (b) | 60 | Format ground truth missing; binding semantics unknown |

**Overall design: 78/100.** The sample file is expected to lift the
schema row to ~95 and the overall design past the ≥90 gate; if the
sample turns out encrypted/obfuscated despite the JSON evidence, the
design falls back to manual-copy guidance + classification fix, and
this plan is revised before any implementation.

## Decisions needed from Karan

1. **Provide the sample export** (steps below) — gates everything.
2. Update-in-place on host+MAC match (recommended) vs always-create
   (would collide with the duplicate guard and strand favorites/state
   on the old profile).
3. Classification fix (a) as denial class, shipped first (recommended).
4. Identity auto-generation (b): build after import, or not at all;
   backfill existing blanks or not.
5. LAN phone-upload phase 2: only if the shared-storage scan fails on his
   TV (recommended), or build it up front for universality.

## Next step: the sample file (exact steps for Karan)

1. On the TV, check for an existing backup first: his install writes
   one on profile save, so `/storage/emulated/0/stbemu.backup-<date>.zip`
   (shared-storage root) likely already exists — take the newest.
   Otherwise open **StbEmu** → Settings → **Save settings and
   profiles** (other installs may instead produce
   `Download/stbemu.back<date-time>.json`).
2. Get that file off the TV by whichever is easiest:
   - **USB:** plug in a USB drive, use any file-manager app on the TV
     to copy the file from the storage root (or Download) to the USB,
     then plug the USB into
     a computer/phone.
   - **Phone transfer:** install a file-sharing app on both TV and
     phone (e.g. LocalSend or Send Files to TV), send the file from
     the TV's storage root / Download folder to the phone.
   - **StbEmu Companion:** if already paired, download the backup to
     the phone from Companion instead — same JSON, no TV file handling.
   - **ADB (power user):** `adb pull
     /storage/emulated/0/stbemu.backup-<...>.zip` from a computer on
     the same network.
3. Share the file **privately** (it contains your portal address, MAC,
   serial, and possibly a password — treat it like a credential; do
   not post it publicly). It will be used only to read the JSON
   *shape*: ZIP entry layout, key names and structure. Its values will not be committed,
   logged, or copied into tests — fixtures will be synthetic with the
   same shape. Delete the backup from shared storage afterwards if
   you don't want it sitting in shared storage.
4. Also worth reporting from the same visit: StbEmu version (free or
   Pro), the TV/box model and Android version, and whether the save
   button confirmed success — that pins the acquisition design to real
   hardware.

## Implementation outline (after gate clears; not authorized yet)

- `StbEmuImport.kt` (pure parser + mapping + outcome classification),
  `StbEmuImportTest` with synthetic fixtures in the sample's shape,
  malformed/foreign-file tests, update-vs-create outcome tests.
- `FleetModel.importStbEmu(text)` mirroring `importAccounts`:
  parse → validate → classify new/update/skip → one providers write →
  plain-language report. No network.
- `ProviderForm` "Import from StbEmu" section (Add flow + Manage
  Profiles entry): explainer, Find-backup button, preview list,
  Import button, report. Paste-text fallback reuses the bulk-import
  field pattern.
- Acquisition: legacy storage permission (`maxSdkVersion`-capped)
  requested in context + scan of **both** known locations
  (`Download/stbemu.back*.json` and storage-root
  `stbemu.backup-*.zip`), newest by timestamp across both; ZIP read
  in memory with the caps above; SAF picker attempt where a picker
  resolves; graceful plain-language fallback to paste/manual.
- Device-identity field labels lose the bare "(optional)" in favor of
  a hint: "Copy these from StbEmu if your provider checks them, or use
  Import from StbEmu."
- Reviews (@code-reviewer, @security-reviewer — security specifically
  on credential handling and fixture hygiene), merge, APK gate, dev3
  asset, spec amendment if behavior warrants.
- TV check: save in StbEmu → import in 777tv → preview shows update →
  identity fields populated → theft test re-run (StbEmu login should
  now produce a clean hop to the sibling with toast, StbEmu keeps
  playing).

## Sources

- Developer docs (StbEmu 2.0.25+): https://docs.stbemu.com/settings/common-settings/
- Companion privacy policy (backup contents, plain JSON):
  https://stbemu.com/privacy-policy/com.mvas.stbemu.companion.html
- Companion listing summary (JSON backup import/export/share, 2.0.25+):
  https://indietower.com/apps/android/com.mvas.stbemu.companion
- Backup filename/location forum report (v2.0, 2021):
  https://www.digitalworldz.co.uk/threads/stbemu-v2-0-backup-settings-using-adblink-problem.472339/
- Free-edition listing mirror (backup FAQ, Android 11+ caveat, free vs
  Pro): https://www.aiting.com/stbemu/com.mvas.stb.emu.free
- Save/restore in setup workflow: https://m.iptvfiesta.org/help-center/article/how-to-setup-iptv-on-android-devices-via-stbemu

## Outcome

Pending sample file and Karan's decisions above. No implementation yet.
