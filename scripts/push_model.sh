#!/bin/bash
# Copies a model file to the phone in 200 MB pieces, skipping pieces already there and waiting when adb drops
# (Wi-Fi debugging drops a lot); then joins them on the phone, checks the SHA-256 and makes the file readable by Hven.
# Run: scripts/push_model.sh ~/models/LFM2.5-8B-A1B-Q4_0.gguf <sha256>
set -e
FILE=$1; SHA=$2; NAME=$(basename "$FILE")
ADB="${ADB:-$HOME/Android/Sdk/platform-tools/adb}"
D=/sdcard/Android/data/io.github.tostapane.hven/files
P=$D/$NAME-parts
LOCAL=$(dirname "$FILE")/$NAME-parts
wait_phone() { until [ "$("$ADB" get-state 2>/dev/null)" = device ]; do sleep 5; done; }

[ -d "$LOCAL" ] || { mkdir "$LOCAL"; split -b 200M -d -a 3 "$FILE" "$LOCAL/part-"; }
wait_phone; "$ADB" shell "mkdir -p $P; rm -f $D/$NAME"
for f in "$LOCAL"/part-*; do
    name=$(basename "$f"); size=$(stat -c %s "$f")
    until [ "$("$ADB" shell "stat -c %s $P/$name 2>/dev/null" 2>/dev/null | tr -d '\r')" = "$size" ]; do
        wait_phone; echo "pushing $name"; "$ADB" push "$f" "$P/$name" >/dev/null 2>&1 || sleep 5
    done
done
wait_phone
if "$ADB" shell "cat $P/part-* > $D/$NAME && rm -r $P && chmod 666 $D/$NAME && sha256sum $D/$NAME" | grep -q "$SHA"; then
    rm -r "$LOCAL"; echo "SHA-256 OK"
else
    echo "SHA-256 MISMATCH"; exit 1
fi
