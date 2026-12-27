#!/usr/bin/env bash
set -euo pipefail
root="$(cd "$(dirname "$0")/.." && pwd)"
jdk="${JAVA_BUILD_HOME:-${JAVA_HOME:-$(dirname "$(dirname "$(readlink -f "$(command -v java)")")")}}"
source "$root/scripts/kotlin.sh"
src="$root/android/src/local/hyprwatch"
# compile OUT ARGS...: kotlinc ARGS into OUT, skipped when the arguments, the JDK, kotlin.sh and the name and
# contents of every input file match the last successful compile there.
compile(){
 local out=$1 a tmp key touched files=("$root/scripts/kotlin.sh"); shift
 for a in "$jdk/release" "$@"; do if [[ -f $a ]]; then files+=("$a"); fi; done
 # A private folder, so two runs at once cannot mix their classes.
 tmp=$(mktemp -d "$out.XXXXXX"); touch "$tmp/.start"
 key=$({ printf '%s\n' "$jdk" "$@"; sha256sum "${files[@]}"; } | sha256sum)
 if [[ -f $out/.stamp && $(<"$out/.stamp") == "$key" ]]; then rm -rf "$tmp"; return; fi
 kotlinc -d "$tmp" "$@" || { rm -rf "$tmp"; return 1; }
 # No stamp if an input was touched since the start, even if it was changed back.
 if touched=$(find "${files[@]}" -cnewer "$tmp/.start") && [[ -z $touched ]]; then printf '%s' "$key" >"$tmp/.stamp"; fi
 rm -rf "$out"; mv "$tmp" "$out"
}
mkdir -p "$root/build/tests"
if [[ ! -f "$root/build/tests/json.jar" ]]; then
 python - "$root/build/tests/json.jar" <<'PY'
from pathlib import Path
import sys,urllib.request
Path(sys.argv[1]).write_bytes(urllib.request.urlopen('https://repo.maven.apache.org/maven2/org/json/json/20250517/json-20250517.jar',timeout=20).read())
PY
fi
# Real SQLite for HealthTables, pinned by checksum.
sqlite_jar="$root/build/tests/sqlite-jdbc-3.49.1.0.jar"
if [[ ! -f "$sqlite_jar" ]]; then
 python - "$sqlite_jar" 5c8609d2ca341deb8c6f71778974b5ba4995c7d32d7c7c89d9392a3e72c39291 <<'PY'
from pathlib import Path
import hashlib,sys,urllib.request
data=urllib.request.urlopen('https://repo.maven.apache.org/maven2/org/xerial/sqlite-jdbc/3.49.1.0/sqlite-jdbc-3.49.1.0.jar',timeout=60).read()
if hashlib.sha256(data).hexdigest()!=sys.argv[2]:sys.exit('Checksum mismatch for sqlite-jdbc')
Path(sys.argv[1]).write_bytes(data)
PY
fi
compile "$root/build/tests/protocol" -jvm-target 17 -Werror "$src/Proto.kt" "$src/Frames.kt" "$src/WatchCrypto.kt" "$root/tests/ProtocolTest.kt"
"$jdk/bin/java" -cp "$root/build/tests/protocol:$kotlin_stdlib" local.hyprwatch.ProtocolTest
# Watch features are Android-free *Feature.kt files; each tests/features/*Test.kt object runs here.
# HealthFeature serves the Health Connect export's routes, so the export and the health rows it reads compile here too.
compile "$root/build/tests/link" -jvm-target 17 -Werror -classpath "$root/build/tests/json.jar" "$src/Proto.kt" "$src/Frames.kt" "$src/HealthCapture.kt" \
 "$src/HealthConnectExport.kt" "$src/HealthApi.kt" "$src/HealthSleepScore.kt" "$src/HealthIngest.kt" "$src/HealthFileId.kt" "$src"/HealthParsers*.kt \
 "$src/WatchNotifications.kt" "$src/WatchFaceStore.kt" "$src/DataUpload.kt" "$src/WatchSession.kt" "$src/WatchAuth.kt" "$src/WatchCrypto.kt" "$src/Http.kt" "$src/Phone.kt" "$src"/*Feature.kt "$src/WatchReconnect.kt" "$src/LinkGuards.kt" \
 "$root/tests/LinkTest.kt" "$root/tests/HealthCaptureTest.kt" "$root/tests/SessionTest.kt" "$root/tests/ReconnectTest.kt" "$root"/tests/features/*.kt
"$jdk/bin/java" -cp "$root/build/tests/link:$root/build/tests/json.jar:$kotlin_stdlib" local.hyprwatch.LinkTest
"$jdk/bin/java" -cp "$root/build/tests/link:$root/build/tests/json.jar:$kotlin_stdlib" local.hyprwatch.HealthCaptureTest
"$jdk/bin/java" -cp "$root/build/tests/link:$root/build/tests/json.jar:$kotlin_stdlib" local.hyprwatch.SessionTest
"$jdk/bin/java" -cp "$root/build/tests/link:$root/build/tests/json.jar:$kotlin_stdlib" local.hyprwatch.ReconnectTest
for t in "$root"/tests/features/*Test.kt; do
 "$jdk/bin/java" -cp "$root/build/tests/link:$root/build/tests/json.jar:$kotlin_stdlib" "local.hyprwatch.$(basename "$t" .kt)"
done
compile "$root/build/tests/health" -jvm-target 17 -Werror "$src/HealthFileId.kt" "$src"/HealthParsers*.kt "$root/tests/HealthParsersTest.kt"
"$jdk/bin/java" -cp "$root/build/tests/health:$kotlin_stdlib" local.hyprwatch.HealthParsersTest
compile "$root/build/tests/notifications" -jvm-target 17 -Werror -classpath "$root/build/tests/json.jar" "$src/Proto.kt" "$src/WatchNotifications.kt" "$src/NotificationFilter.kt" "$root/tests/NotificationsTest.kt"
"$jdk/bin/java" -cp "$root/build/tests/notifications:$root/build/tests/json.jar:$kotlin_stdlib" local.hyprwatch.NotificationsTest
compile "$root/build/tests/ingest" -jvm-target 17 -Werror -classpath "$root/build/tests/json.jar" "$src/HealthFileId.kt" "$src"/HealthParsers*.kt "$src/HealthIngest.kt" "$src/HealthApi.kt" "$src/HealthSleepScore.kt" \
 "$src/HealthTables.kt" "$src/HealthCapture.kt" "$src/Proto.kt" "$src/Frames.kt" "$src/Http.kt" "$src/HealthConnectExport.kt" \
 "$src/HealthImport.kt" "$root/tests/JdbcSql.kt" "$root/tests/HealthIngestTest.kt" "$root/tests/HealthTablesTest.kt" "$root/tests/HealthSleepScoreTest.kt" "$root/tests/HealthSleepApiTest.kt" \
 "$root/tests/HealthConnectExportTest.kt" "$root/tests/HealthImportTest.kt"
"$jdk/bin/java" -cp "$root/build/tests/ingest:$root/build/tests/json.jar:$sqlite_jar:$kotlin_stdlib" local.hyprwatch.HealthIngestTest
"$jdk/bin/java" -cp "$root/build/tests/ingest:$root/build/tests/json.jar:$kotlin_stdlib" local.hyprwatch.HealthSleepScoreTest
"$jdk/bin/java" -cp "$root/build/tests/ingest:$root/build/tests/json.jar:$kotlin_stdlib" local.hyprwatch.HealthSleepApiTest
"$jdk/bin/java" -cp "$root/build/tests/ingest:$root/build/tests/json.jar:$sqlite_jar:$kotlin_stdlib" local.hyprwatch.HealthConnectExportTest
"$jdk/bin/java" -cp "$root/build/tests/ingest:$root/build/tests/json.jar:$sqlite_jar:$kotlin_stdlib" local.hyprwatch.HealthImportTest
compile "$root/build/tests/http" -jvm-target 17 -Werror -classpath "$root/build/tests/json.jar" "$src/Http.kt" "$root/tests/HttpTest.kt"
"$jdk/bin/java" -cp "$root/build/tests/http:$root/build/tests/json.jar:$kotlin_stdlib" local.hyprwatch.HttpTest
compile "$root/build/tests/backup" -jvm-target 17 -Werror "$src/Backup.kt" "$root/tests/BackupTest.kt"
"$jdk/bin/java" -cp "$root/build/tests/backup:$kotlin_stdlib" local.hyprwatch.BackupTest
# Host stubs replace NotesStore and WatchConnection; NotesSync and SyncGuards are the real sources.
compile "$root/build/host-tests" -jvm-target 17 -Werror -classpath "$root/build/tests/json.jar" "$root"/tests/host/local/hyprwatch/*.kt "$src/NotesSync.kt" "$src/SyncGuards.kt" "$src/WatchSync.kt"
"$jdk/bin/java" -cp "$root/build/host-tests:$root/build/tests/json.jar:$kotlin_stdlib" local.hyprwatch.SyncTest
"$jdk/bin/java" -cp "$root/build/host-tests:$root/build/tests/json.jar:$kotlin_stdlib" local.hyprwatch.NotesBatchTest
"$jdk/bin/java" -cp "$root/build/host-tests:$root/build/tests/json.jar:$kotlin_stdlib" local.hyprwatch.WatchSyncTest
# Agents on Wi-Fi: pairing against the PC's vectors, agent tokens, and the LAN listener's routes and refusals.
compile "$root/build/tests/agents" -jvm-target 17 -Werror -classpath "$root/build/tests/json.jar" "$src/Http.kt" "$src/Agents.kt" "$root/tests/AgentsTest.kt"
"$jdk/bin/java" -cp "$root/build/tests/agents:$root/build/tests/json.jar:$kotlin_stdlib" local.hyprwatch.AgentsTest "$root/tests/agent-pairing-vectors.json"

(cd "$root/plugin" && node --test test/*.test.ts)
node --test "$root/tests/ui-sync.test.cjs"
