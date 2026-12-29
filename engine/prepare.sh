#!/usr/bin/env bash
# Prepara in $1 il motore AirPlay: doubletake (LGPL-3.0) a una versione fissata, più il ponte per Android.
# Niente git submodule: questa repo usa SHA-256, doubletake SHA-1.
set -euo pipefail
commit=456ae033578bd012f51470a697bf281e023e516e
src=$(cd "$(dirname "$0")" && pwd); out=$1
rm -rf "$out"
git init -q --object-format=sha1 "$out"
git -C "$out" fetch -q --depth 1 https://github.com/omarroth/doubletake.git "$commit"
git -C "$out" checkout -q FETCH_HEAD
rm -rf "$out/.git"
cp -a "$src/airplaylib" "$out/airplaylib"
cp "$src/push_media.go" "$out/internal/airplay/"
# Il volume della TV resta com'è: di suo doubletake lo porta a -20 dB (33 su 100) quando non lo conosce
old='return s.known && (s.adjusted || s.muted || s.resendOnStart)'
grep -qF "$old" "$out/internal/airplay/mirror.go"
OLD=$old perl -0pi -e 's/\Q$ENV{OLD}\E/return false/' "$out/internal/airplay/mirror.go"
