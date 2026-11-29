#!/bin/bash
export PATH=/data/data/com.termux/files/usr/bin:$PATH
APK=$(ls -t ~/storage/shared/Download/jarvis-ci/*/*.apk 2>/dev/null | head -n 1)
if [ -n "$APK" ]; then
    echo "$(date): Installing $APK" >> ~/workflows/Checkmate/install_log.txt
    adb install -r "$APK" >> ~/workflows/Checkmate/install_log.txt 2>&1
else
    echo "$(date): No APK found" >> ~/workflows/Checkmate/install_log.txt
fi
