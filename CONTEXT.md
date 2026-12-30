# Context

Hypr Watch shares one Android SQLite database with the phone WebView and
PC browser. Android listens on 127.0.0.1:8766. ADB forwards that port over
USB. A generated bearer token, strict Host/Origin checks and a self-only CSP
protect note operations. The watch auth key remains in Android private storage.
When the user allows it, paired computers also reach part of the API over
Wi-Fi, through a separate TLS listener (see the end of this file).

The Android app is Kotlin on the platform SDK (no AndroidX), built without
Gradle by scripts/build-android.sh. Its UI is the same HTML/CSS/JS served to the
PC, hosted in a WebView that receives the system bar sizes as `--safe-top` and
`--safe-bottom` and follows the system light/dark theme. It has three tabs:
Notes, Health (today, trends, sleep, workouts) and Settings (health profile,
watch notifications).

The app owns the watch connection and is meant to replace Mi Fitness. Mi
Fitness is needed once, to bind the watch; the auth key comes from that
binding. The USB helper disables Mi Fitness and force-stops Gadgetbridge before
connecting, and re-enables Mi Fitness on release if it was enabled before.

Android holds a Bluetooth Classic SPP connection to the bonded Redmi Watch 5
Active. Protocol v2 uses authenticated Xiaomi nonce/key derivation and AES
session encryption. Command 17/14 reads task slots; 17/15, 17/17 and 17/18 create,
edit and delete reminders. Notes always use repeat mode 15, reminder disabled,
source 1 and open status 1. Firmware 2.2.105 preserves these extra task fields
and reports status 2 plus a changed timestamp on watch completion.

The link layer (Frames.kt) is a go-back-N send window on 8-bit sequence
numbers. Acks are cumulative; a nack resends from the expected frame; a frame
with no ack is resent every 10 seconds and the link drops after the third
timeout. Frames stay until acked, never evicted, and a send is refused while
128 are unacked. A writer thread does the socket writes, so a stalled socket
blocks neither the reader nor the timers. Received data frames are acked, then
checked against a per-sequence CRC-32 so a resend after a lost ack is handled
once. Channel 1 carries commands, channel 5 activity file data, and channel 2
upload data from the phone: plaintext, numbered in the same window, and held
back while as many frames as the watch's session-config tx window (at most 4)
await an ack, so commands never wait for it. Paced commands (health file
requests and acks) are held back the same way. An upload frame larger than the
session config's max packet, its 8-byte header included, is refused. Each link
reset starts a new epoch; upload data names its epoch, so frames a reset
dropped are never counted as acked. During an upload, from its reservation or
22/0 request until it ends, every received frame is traced (kind, channel,
opcode, command; no payload), and a reset logs one line on where the upload
stood, also before its first chunk. Replies go to
the one pending request; other commands go to handlers registered by type and
subtype. Health and notification sends are fire-and-forget and wait only for
link acks.

WatchReconnect keeps the link up while the app owns the watch: an explicit
connect (API, restore) claims it once it authenticates, and an explicit
disconnect releases it; a failed explicit connect changes nothing. Both are
kept in private prefs with the last drop, and a restore's restart connects
only when the app owns the watch or never released it. Service start (a boot
or update receiver starts the service only when owned and Bluetooth is
allowed; it is always sticky, a restart after a kill stops again unless
owned, and a refused foreground start stops it without a restart), Bluetooth
on and pairing the watch try at once and start the backoff over. An ACL link to
the paired watch tries at once but keeps the backoff; within 15 s of an
attempt's end it is likely that attempt's own, so it tries once those 15 s
end only if the link is still up and the backoff timer is not due first. A
drop or failed attempt retries after 5 s, 15 s, 60 s, then every 5 minutes, on
an in-process timer backed by a `Phone.at` wakeup, which hands the attempt to
the reconnect thread under its own bounded wakelock. A phone-side failure (Bluetooth off, no paired watch)
waits for Bluetooth or the watch instead; a key problem (missing, invalid, or
the watch rejecting authentication) waits for an explicit connect. A trigger
while an attempt runs or the link is up does nothing, and an explicit connect
then joins that attempt. Attempts are numbered, and while one is under way the
end of an older one changes nothing. A connect checks it is still wanted once
its socket exists and again when it authenticates, closing a link released
meanwhile (only while that socket is still the current one).

WatchSession wires one link: reminder commands, feature requests and
submitted feature tasks run one at a time on a command thread; watch commands,
chunks and connect hooks on the reader thread; notifications on the listener's
thread. WatchAuth authenticates after each session config.
If the watch sends its session config again on an open link, the session is
treated as disconnected and reconnects after the next 1/27; `/status` shows
`connecting` meanwhile. Each session config and each disconnect starts a new
session generation under WatchAuth's lock: a 1/27 counts only while its
authentication is under way, the authentication deadline only in the
generation that armed it, and the connect hooks run under that lock, so a
disconnect lands before or after all of them. The link refuses encrypted
sends from a session config until its 1/27; a reminder request registers and
enqueues under the link lock, so a restart either fails it at once or refuses
it.

HealthCapture asks for today's (8/1) and past (8/2) file lists, then requests
one file at a time (8/3). HealthStore keeps raw files in `health.db`, one row
per file id and version; its SQL lives in HealthTables, which host tests run on
real SQLite. health.db opens, and runs any schema upgrade, on the ingest
thread and the commands thread at service start, never on the main thread:
features read no settings at install, and connects wait on the commands thread
for the open. Meanwhile the server answers the page and the notes routes;
health routes, health import, `/api/status` and a watch connect wait for it.
A failed open is kept, so the upgrade runs once: every later health.db call
fails at once with its error, and the service stops, as a failed start did.
A version is its exact bytes, keyed by its CRC-32, plus n * 2^32
for the n-th other bytes with the same CRC-32. A version fetched from the past
list is `complete`.
The watch sends the next file only after the previous one is acked (8/5), so
each file is acked once its raw bytes are stored, never before. health.db and
notes.db run with `synchronous=FULL`, so a commit that was acked to the watch
or written to it survives a power cut. A past id
already stored complete is acked again when listed. Requests and acks are
paced sends; one the link holds back holds the run until a link ack. Owed acks
go out only between files: before the next request, after a file that arrived
late, or while the requested file has not started. A file too short or with a
bad CRC is fetched once more, then stored as an invalid version (keyed by the
CRC-32 of all its bytes; ingest reports it invalid) and acked. A file over
4 MB is not stored or acked. Its arriving id, observed size and time are kept
in health.db settings; its remaining chunks are drained and later syncs leave
that id unrequested. Sync status shows one warning with the number left on
the watch. The arriving id is checked even when its buffer was discarded.
Three consecutive file timeouts end a capture with its fetched/total counts.
Automatic captures fetch up to
2,000 files; a user sync drains all listed files, including any deferred by
the automatic capture it joins. A screen unlock capture skips each id on
today's list that it stored within the last hour (in memory, so a service
restart fetches again); connect, a user sync and the past list still fetch
it. A clean capture that skipped one leaves `last_success_at` as it was and
clears `last_error`. A
health read whose `to` or `date` is today starts a capture of today's files
unless a capture succeeded, or a read started one, in the last 15 minutes; a
running unlock capture then fetches what it skipped. Lowering the `unlock_sync_minutes`
setting does not make today fresher than that. HealthIngest runs on a
background thread after each new version. For each id it keeps the rows of the
newest version that parses, in minute, daily, sleep, manual-sample and workout
tables. Any new version of an id makes it pending again, even one whose
phone-clock `first_seen` sorts below the newest. A storage error leaves the id
pending for the next pass; only parse outcomes are recorded. Every file keeps its own rows; reads pick a
winner per key by file rank, and per night by finished, then SLEEP over
SLEEP_STAGES, then rank. Raising the parser version re-ingests all files.
Per local day and watch-clock hour, `health_minute_hours` holds the totals of
the minute rows the reads show. The SQL that selects those rows also groups
them, so the totals follow the same winner and import rules; each minute write
rebuilds the dates it can change in its own transaction. Every schema upgrade
empties them, and the ingest thread rebuilds them in 60-day chunks, newest
first, one transaction each, resuming after a restart; a read uses the totals
only when every day in its range is built. `/health/days` and 60-minute series
read the totals; finer series, sleep nights and the Health Connect export read
minutes.
HealthApi serves the read routes. The health profile goes to the watch (8/0)
only after the user saves one, and again on each connect.

HealthConnectExport copies those reads to Android Health Connect (Android 14+,
off by default) on its own thread, 20 seconds after an ingest pass that
ingested a file, and on demand. HealthConnectMap turns one day's rows into
plain records whose clientRecordId is the type and the record's time; the
version is the run's start time, or one more than the last run's when the
clock stepped back, so a repeat run updates instead of adding. Each ingest of
a file takes the next number from the `ingest_seq` setting (health_ingest.seq),
which never goes back. A run exports the days with rows from files ingested
after the previous run read that number (every day on the first run, after
"export all", or once another type is allowed), newest first, and keeps the
days still to go in the settings table, so an interrupted run resumes, by
itself 15 minutes after a failure. That list is saved every 5 seconds and
when a run ends or fails, so a crash repeats at most those seconds of days.
Records still running (this minute) wait for a later run and keep their day
pending, and a batch Health Connect rejects is halved until the bad records
stand alone and are left out. For the last 3 days it keeps a CRC-32 per sent
record, one setting per day so a run rewrites only the days it changed:
unchanged records are skipped, and ids the day no longer has (a night whose
winning record moved) are deleted. A day leaving those 3 keeps one digest of
its fingerprints, so an older day that comes back with the same records (a
re-ingest after a parser change) is skipped whole; "export all", a type
allowed again and a restore drop the digests.
HealthConnectWriter builds the framework records and waits for each call; its
errors never quote values. A call that throws at once counts as a rejected
record only for IllegalArgumentException; anything else fails the run, which
keeps its days.

DataUpload sends one file at a time: 22/0 with type, MD5 and size; the watch's
22/0 ack gives the chunk size; the payload goes out on channel 2 in parts as
link acks free room, and the upload is done when the last part is acked. A
watch refusal, no answer in 10 seconds, no ack progress in 35 seconds or the
end of the session fails it. Notification icons (7/16 query, 7/15 reply and
request, type 50) and watch face installs (4/4, type 16, then the watch's
install result 4/5, 4/1 and a list re-read) use it. A face install is done
only when the re-read list holds the face, or the watch reported success and
the list read went unanswered; otherwise it fails. A face install reserves the uploader before its 4/4 and keeps
it into the upload, so no icon slips in; refusal, timeout or disconnect gives
it back, and switching or deleting faces answers 409 while an install runs.
Each time the uploader frees up, waiting icons start; an icon leaves its queue
only under a reservation, so a start that loses a race never strands it. Icon queries are answered
only for apps forwarded lately, without asking Android on the reader thread;
the icon is drawn on the commands thread. The face upload route alone accepts
an 8 MiB body, one such body at a time (a second answers 409 before its body
is read). Its base64 is decoded straight from the body bytes when the body is
just `{"data": "..."}`.

WristNotificationListener forwards posted notifications from allowed packages,
and incoming calls when enabled; both default to off. WatchNotifications
encodes 7/0 and 7/1, maps Android keys to watch ids, and turns watch dismiss,
open, reject and ignore into phone actions. Owed removals and a ringing call
the link refused are sent, in that order, once the send window has room. Ignore is a no-op. Titles and
bodies go only to the watch: they are never logged, stored or returned by the
API.

Watch features (WatchFeature.kt) are how the app grows. A feature is one
Android-free `*Feature.kt` file plus one line in `appFeatures` (WatchFeature.kt),
the list NotesService installs and the host tests install too. Its order is
the connect-hook order: device first, so the watch clock is set before
anything else, then health (profile, then file sync), health settings, live
heart rate, notifications, then the rest. Through FeatureHost a feature
handles watch commands, sends fire-and-forget, requests on the command thread
(a request from a handler, hook or timer throws instead of blocking the link),
adds routes that NotesService tries after its own and after the token and
Host/Origin checks, adds an object to `/status` under its name, and keeps
JSON settings in `health.db` under `feature.<name>.`. Of two routes matching a
path, a literal segment beats a parameter; routes of the same shape are
refused at install. A route that waits on the watch or the network runs as an
operation: one per feature and two across features, so the other two HTTP
threads stay free; a competing one answers 409. A status that throws becomes
`{error}` for that feature only. Android services come through the Phone port
(AndroidPhone on the device). A task submitted in one session never runs in
the next. Reminder sync stays outside the seam. Guide: docs/watch-features.md.

Feature replies carry no request id. The watch answers in order, so per
command the n-th reply of a session answers the n-th send. A reply that timed
out stays owed: when it comes it updates the cache and answers nothing, so a
later route never verifies against a stale list. Multi-step watch writes
(alarms, watch faces, health settings) check their session under the
feature's lock at every send, so no step reaches a later session. A health
settings block written but not yet read back cannot be edited again; refusing
such an edit reads the block again, as does a read-back still missing after
10 seconds, which then counts as lost. Settings reads are counted per block,
so a reply to a read sent before the latest write neither confirms it nor
replaces the cached block.

WatchSync coordinates the shared Sync control and `POST /api/sync` on its own
worker. Its explicit phase is idle, connecting, notes, health, processing, done
or failed. A second request joins the run. It connects through Connects, joins
or starts HealthCapture, drains the notes batch on NotesSync's worker, polls
capture counts, and waits for a HealthIngest pass before completing. Capture
returns one completion future per run, so a later automatic capture cannot
replace the result a caller joined. Notes needing attention, capture errors,
deferred files or processing failures report failed; oversized files are
reported with one warning without failing the run. Each file contributes once
to completed progress, after its transfer ends. A note failure still lets
health finish. `GET /api/sync` and `/status.sync` expose the phase, counts,
readable error and times. The last complete success is persisted in notes meta.
The shared top bar polls once a second on every tab while running, then shows
relative and absolute completion times or a persistent error with Retry sync.
Automatic sync schedules remain independent, with their details in
`notes_sync` and `health` also shown by the shared control. The processing
pass retries pending raw files but reports failures only for ids saved by the
joined capture, so another capture cannot fail it by adding pending files.
The optional Health Connect export follows ingest
and is outside the combined run.

NotesSync serializes cycles. It records an intent in SQLite before a write and
verifies the result with a fresh list before binding an id. An interrupted
write or initial capability probe is reconciled before any further writes. A
full note cannot be deleted while either intent refers to it, and deletion
checks run under the same store lock used by sync. Automatic cycles make one
mutation to limit long Bluetooth stalls. A cycle reads only notes linked to or
wanted on the watch, and commits nothing when neither side changed. A requested full sync repeats these
verified cycles until the batch is checked, including the second read for
removals. Reads confirming a missing write, probe or reminder wait at least
15 seconds before another cycle can count a missing read. Id, title, source, no-alert mode and write timestamp identify
bridge-owned tasks. Changes to those identity fields pause mutation.
Completion is the supported exception: unchanged identity text/source/mode,
completed status and a monotonic timestamp must survive a second read. Two
authoritative reads confirm disappearance, including an empty final list.
No watch push is known for a task changed on the wrist, so the cycle runs
every 15 seconds while the screen is on, a change is under way, or an API
caller asked within the last minute; otherwise it reads only every 5 minutes.
Screen on, and a notes read over the API, read the list first (the API waits
up to 5 seconds) when the last read is older than 15 seconds.

UI saves use an optional revision precondition to avoid overwriting a note
changed on another device. All full note data remains in the SQLite notes
record when a watch task is completed or removed.

The local TypeScript MCP server (plugin/server, run by Node without a build
step, with the `hypr-watch` command line beside it) exposes only supported
note, connection, health and notification-setting operations, over the Wi-Fi
pairing when there is one, else USB. Its USB handoff pauses Mi Fitness and
saves its prior enabled state, then restores it on release, only once the app
released the watch (over the API, or by a force-stop and deleting its
ownership over ADB). It never exposes
firmware upload, arbitrary Bluetooth commands, raw health files or the watch
authentication key.

Hardware-unverified: whether the firmware handles an alarm command (17/0-17/9)
while a reminder command (17/14-17/18) awaits its reply; routing keeps the
replies apart. Feature reply counting assumes each reply arrives once and in
order; an unsolicited alarm list (also unverified) would take a late reply's
place. Whether the watch sends 17/0-17/5 or 17/9 on its own when alarms change
on the wrist, or a one-time alarm turns itself off after ringing, is
unverified too: the app reads the list again on such a command and two
minutes after a one-time alarm's time (again at 10 and 20 minutes while it
stays on), on a wakeup alarm that Android may run late. Feature settings reads (SQLite) also
run on the reader thread in a few handlers; they are small and have not been
moved.

Backup and restore (PhoneBackup, file format in Backup.kt) run only from the
phone's Settings, never over the API or MCP, since the file holds the watch
key. Each database is copied after a WAL checkpoint under the lock its writes
take. A restore decrypts and checks everything first, stops the service
(one created meanwhile waits for the restore's start command), swaps the files with a marker that lets the next start roll a half-done swap
back, then restarts the service and connects the watch. When Android refuses
that restart from the background, the Activity starts the service once it is
in front.

Agents on Wi-Fi (Agents.kt, Android-free and host-tested; AgentLan.kt) are
off by default. While on, the service keeps running without the watch and
listens with TLS on port 8767 of every interface, closing each socket whose
local address is not on the current Wi-Fi network or whose peer is not on its
link (a NetworkCallback on TRANSPORT_WIFI keeps those addresses and prefixes),
so an address change needs no rebind. Sockets are capped at 8, 2 per peer,
and one that hasn't made an authenticated request 15 s after accept is
closed; any failure, an Error included, ends only its own request.
The TLS key is an AndroidKeyStore EC P-256 key with the keystore's self-signed
certificate, handed to the TLS stack by a key manager that returns it for EC
suites only; it never leaves the keystore, so a reinstall means pairing again,
and computers pin the SHA-256 of its SubjectPublicKeyInfo. The listener serves
no page and only the routes the MCP tools call, refuses any request with an
Origin header, and takes only per-computer `hwa1_` tokens, never the loopback
token; management (`/api/agents*`: the switch, pairing, revoking) is
loopback-only, so a paired computer can't pair others. Pairing is an
8-symbol code the phone shows for 2 minutes with 5 tries in all; both proofs
are HMACs under a PBKDF2 key over the code and the certificate pin, so a
man in the middle's certificate fails like a wrong code and a captured proof
costs 200,000 iterations per guess. `files/agents.json` holds only token
hashes and stays out of backups. NsdManager advertises `_hyprwatch._tcp`
with the phone id and whether a code is open; it is only an address hint. A
request holds a partial wakelock from its finished handshake for at most 45
seconds; nothing keeps the phone or Wi-Fi awake between requests. The pairing
window runs on elapsedRealtime. An unreadable agents.json is moved aside and
the service starts with Wi-Fi access off.


Sleep detail uses a deterministic phone-side score. Every night uses the same
point table, including nights whose REM measurement is missing. Deep/light/REM inputs
at zero or missing use the described 30%/50%/remainder fallback for scoring only;
the API marks these factors assumed and never invents measured stage segments.
Ratios truncate to integer percentages, and the final weighted score truncates
toward zero. Only finished non-nap sessions contribute; sessions ending on the
same local day are combined and must total at least 180 minutes. Regularity compares the previous local wakeup day's
night, with the neutral 41-minute default when absent. This is a local estimate,
not a guarantee of the score other apps show. Signed watch timezone offsets
supply the local bedtime, including timezones west of UTC.

Health schema 8 renames quality to breathing_quality and adds per-session nap,
wake-count, assist-series and bed metadata. The upgrade copies existing sleep
rows inside the database upgrade transaction, retaining raw files and settings.
Parser version 4 then re-ingests stored raw versions. v5 validity starts at
startTime. v6's fixed HRV header and HRV series are consumed in schema order;
HR, SpO2, HRV and snore samples are retained by session. Respiration and RR
packets are retained as undecoded payloads because their sample widths, units
and timestamp scale are not documented. No breathing-rate values are guessed.
Subtype 2 v2 naps use timestamp/stage changes, with NOT_SLEEP delimiting naps.
The opaque feature tail is not re-staged with the proprietary phone model.
