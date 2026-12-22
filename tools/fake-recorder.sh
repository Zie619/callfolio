#!/bin/zsh
# Runs a stand-in recorder on this Mac over real Bluetooth, for testing Callfolio on the iPhone. Ctrl-C to stop.
set -euo pipefail
cd "$(dirname "$0")/.."
OUT=$(mktemp -d)/fake-recorder
swiftc -O -o "$OUT" tools/fake-recorder/main.swift Callfolio/Recorder/FakeRecorder.swift Callfolio/Recorder/RecorderProtocol.swift Callfolio/Recorder/RecorderClient.swift
exec "$OUT" "${1:-$PWD/CallfolioTests/Fixtures}"
