#!/bin/bash
# Pair the phone with the bench, play "Last Christmas" from the first Home playlist, tap the mic button.
export MSYS_NO_PATHCONV=1
CODE=$(curl -s http://127.0.0.1:8096/pair | python -c "import sys,json;print(json.load(sys.stdin)['code'])")
adb shell am start -S -n win.milmanart.xmusic/.app.MainActivity --es connect_url ws://10.0.2.2:8095/v1/ws --es connect_pair "$CODE" >/dev/null
sleep 9
adb shell input tap 232 600; sleep 4
adb shell input tap 450 945; sleep 8
adb logcat -c
adb shell input tap 685 2048
echo "mic tapped at $(date +%T.%3N)"
