#!/bin/bash
set -euo pipefail

ASSETS_DIR="app/src/main/assets"
LIBS_DIR="app/libs"

download_if_missing() {
	local output_path="$1"
	local source_url="$2"

	if [ -s "$output_path" ]; then
		echo "Already exists, skipping: $output_path"
		return
	fi

	mkdir -p "$(dirname "$output_path")"
	curl -L --progress-bar -o "$output_path" "$source_url"
}

echo "Downloading Silero VAD model..."
mkdir -p "$ASSETS_DIR/silero-vad"
download_if_missing \
	"$ASSETS_DIR/silero-vad/silero_vad.onnx" \
	"https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/silero_vad.onnx"

echo "Downloading sherpa-onnx AAR..."
mkdir -p "$LIBS_DIR"
download_if_missing \
	"$LIBS_DIR/sherpa-onnx-1.12.32.aar" \
	"https://github.com/k2-fsa/sherpa-onnx/releases/download/v1.12.32/sherpa-onnx-1.12.32.aar"

echo "Done."
