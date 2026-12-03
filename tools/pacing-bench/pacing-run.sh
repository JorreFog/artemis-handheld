#!/bin/bash
# Artemis Handheld pacing run on a handheld over adb (Linux KDE host running Vibepollo, debug build).
#   odin-pacing-run.sh <mode: latency|balanced|smoothness|cap-fps> <seconds> [fps]
# Starts the Desktop stream, puts ffplay's synthetic testsrc2 full screen on Vibepollo's virtual display
# (never the real monitor: it is killed before the stream stops), collects HHPACING lines from logcat.
set -u
D=$(cd "$(dirname "$0")" && pwd)
mode=$1 secs=$2 fps=${3:-120}
P=com.limelight.handhelddebug
F=shared_prefs/${P}_preferences.xml
HOST_UUID=${HOST_UUID:?set HOST_UUID to the host's serverinfo uniqueid}
DESKTOP_APPID=${DESKTOP_APPID:?set DESKTOP_APPID to the Desktop app id}
out="$D/run-$mode-${fps}fps-$(date +%H%M%S).log"
ff=; sid=
cleanup() {
    [ -n "$ff" ] && kill "$ff" 2>/dev/null
    for p in $(pgrep -x ffplay); do tr '\0' ' ' < /proc/$p/cmdline | grep -q artemis-testsrc && kill "$p"; done
    [ -n "$sid" ] && qdbus6 org.kde.KWin /Scripting org.kde.kwin.Scripting.unloadScript artemis-testsrc >/dev/null 2>&1
    sleep 0.5
    # Quit the session on the host too (not just the client): debug-build broadcast -> the stream's own quit path
    if [ -n "$(adb shell pidof $P)" ]; then
        adb shell am broadcast -a $P.HH_QUIT_SESSION -p $P >/dev/null
        for i in 1 2 3 4 5 6 7 8 9 10; do
            journalctl --since "-15s" -g "terminal app end" -o cat 2>/dev/null | grep -q . && break
            sleep 1
        done
    fi
    adb shell am force-stop $P
    for p in $(pgrep -x ffplay); do tr '\0' ' ' < /proc/$p/cmdline | grep -q artemis-testsrc && echo "WARNING: ffplay $p still running" >&2; done
}
trap cleanup EXIT INT TERM

adb shell am force-stop $P
adb shell "run-as $P sed -i -e 's#<string name=\"frame_pacing\">[^<]*<#<string name=\"frame_pacing\">$mode<#' -e 's#<string name=\"list_fps\">[^<]*<#<string name=\"list_fps\">$fps<#' $F"
adb shell run-as $P cat $F | grep -E '"frame_pacing"|"list_fps"' >&2
adb logcat -G 16M; adb logcat -c
adb shell am start -n $P/com.limelight.ShortcutTrampoline --es UUID $HOST_UUID --es AppId $DESKTOP_APPID >/dev/null

i=0; virt=
while [ $i -lt 80 ]; do
    kscreen-doctor -o 2>/dev/null | sed 's/\x1b\[[0-9;]*m//g' | grep -q "^Output: [0-9]* Virtual" && { virt=1; break; }
    sleep 0.5; i=$((i+1))
done
[ -z "$virt" ] && { echo "no virtual display appeared" >&2; exit 1; }
qdbus6 org.kde.KWin /Scripting org.kde.kwin.Scripting.unloadScript artemis-testsrc >/dev/null 2>&1
sid=$(qdbus6 org.kde.KWin /Scripting org.kde.kwin.Scripting.loadScript "$D/place-testsrc.js" artemis-testsrc 2>/dev/null)
qdbus6 org.kde.KWin /Scripting/Script$sid org.kde.kwin.Script.run >/dev/null 2>&1
ffplay -loglevel error -an -fs -window_title artemis-testsrc -f lavfi \
    -i "testsrc2=size=1920x1080:rate=$fps,noise=alls=10:allf=t+u" >/dev/null 2>&1 &
ff=$!
sleep 8
adb exec-out screencap -p > "${out%.log}.png"
# Ground truth: SurfaceFlinger's per-frame desired/actual present/ready times for the stream layer
L=$(adb shell dumpsys SurfaceFlinger --list | grep "SurfaceView\[$P/com.limelight.Game\](BLAST)" | head -1 | tr -d '\r')
end=$(( $(date +%s) + secs ))
: > "${out%.log}.sf"
while [ "$(date +%s)" -lt "$end" ]; do
    adb shell dumpsys SurfaceFlinger --latency "'$L'" >> "${out%.log}.sf"
    sleep 0.4
done
adb logcat -d | grep -a "HHPACING\|HHFRAME\|Decoder name\|Configuring with format" > "$out"
echo "$out"
