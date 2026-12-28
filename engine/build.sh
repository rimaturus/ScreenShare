#!/usr/bin/env bash
# Compila il motore AirPlay in app/libs/airplaylib.aar. Servono Go, ANDROID_HOME e l'NDK.
# Uso: engine/build.sh [android/arm64,android/amd64]
set -euo pipefail
root=$(cd "$(dirname "$0")/.." && pwd)
work=${TMPDIR:-/tmp}/screenshare-engine
mobile=v0.0.0-20260611195102-4dd8f1dbf5d2
"$root/engine/prepare.sh" "$work"
mkdir -p "$root/app/libs"
export PATH="$(go env GOPATH)/bin:$PATH"
go install "golang.org/x/mobile/cmd/gomobile@$mobile" "golang.org/x/mobile/cmd/gobind@$mobile"
cd "$work"
go get -tool "golang.org/x/mobile/cmd/gobind@$mobile"
gomobile bind -tags no_gstreamer -trimpath -target "${1:-android/arm64}" -androidapi 34 \
  -ldflags="-s -w -extldflags=-Wl,-z,max-page-size=16384" -o "$root/app/libs/airplaylib.aar" ./airplaylib
