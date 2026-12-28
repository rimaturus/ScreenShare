#!/usr/bin/env bash
# Gira dentro android-emulator-runner: finta TV e pagina web sul PC, app sull'emulatore (10.0.2.2 = PC).
set -uo pipefail
/tmp/receiver/doubletake-test-receiver -listen 0.0.0.0:7000 -profile modern -auth pin -code 1234 -stats-interval 5s > tv.log 2>&1 &
python3 -m http.server 8000 -d /tmp/page > /dev/null 2>&1 &
adb logcat -c
./gradlew --no-daemon connectedDebugAndroidTest -Pandroid.testInstrumentationRunnerArguments.clearPackageData=false
status=$?
adb logcat -d -s ScreenShare:V AndroidRuntime:E TestRunner:I GoLog:V MediaCodec:W > logcat.txt
mkdir -p shots
cp app/build/outputs/connected_android_test_additional_output -r shots/ 2>/dev/null
adb pull /sdcard/Android/data/com.rimaturus.screenshare/files shots/ || true
for f in shots/files/*.h264; do ffmpeg -loglevel error -y -i "$f" -vf "select='not(mod(n,20))',scale=640:-1" -fps_mode vfr -frames:v 2 "${f%.h264}-%d.png"; done
kill %1; sleep 2; tail -40 tv.log
exit $status
