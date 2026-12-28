#!/usr/bin/env bash
# Gira dentro android-emulator-runner: finta TV e pagina web sul PC, app sull'emulatore (10.0.2.2 = PC).
set -uo pipefail
/tmp/receiver/doubletake-test-receiver -listen 0.0.0.0:7000 -profile modern -auth pin -code 1234 -stats-interval 5s > tv.log 2>&1 &
python3 -m http.server 8000 -d /tmp/page > /dev/null 2>&1 &
adb logcat -c
adb shell settings put global hide_error_dialogs 1 # avvisi di altre app sull'emulatore
# non connectedAndroidTest: disinstalla l'app alla fine e con lei le immagini da controllare
./gradlew -q installDebug installDebugAndroidTest || exit 1
adb shell am instrument -w com.rimaturus.screenshare.test/androidx.test.runner.AndroidJUnitRunner | tee instrument.txt
grep -q '^OK (' instrument.txt; status=$?
adb logcat -d -s ScreenShare:V AndroidRuntime:E ActivityManager:E > logcat.txt
mkdir -p shots
adb pull /sdcard/Android/data/com.rimaturus.screenshare/files shots/ > /dev/null
for f in shots/files/*.h264; do ffmpeg -loglevel error -y -i "$f" -vf scale=640:-1 -update 1 "${f%.h264}.png"; done
[ $status = 0 ] || tail -150 logcat.txt
kill %1; sleep 2; grep -v '^stats' tv.log | tail -20; tail -3 tv.log
# miniature nel registro, per guardarle senza scaricare gli artefatti
for f in shots/files/*.png; do
  ffmpeg -loglevel error -y -i "$f" -vf "scale='min(480,iw)':-1" -q:v 6 /tmp/s.jpg && echo "IMG $(basename "$f") $(base64 -w0 /tmp/s.jpg)"
done
exit $status
