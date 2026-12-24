#!/bin/sh
# Runs the real recorder and server on this computer with a fake camera, at http://127.0.0.1:8080
cd "$(dirname "$0")/.."; mkdir -p /tmp/t
javac -nowarn -d /tmp/t app/src/main/java/app/perch/core/*.java test/Sim.java || exit 1
export TZ=${TZ:-Asia/Kolkata}
FONT=$(fc-match -f '%{file}' sans)
# With PIPE set, GATE is a video to film and the same pictures go to the part that looks for people
[ -n "$PIPE" ] && { rm -f "$PIPE"; mkfifo "$PIPE"; EXTRA="-map 0:v -vf fps=2.5,format=yuv420p,scale=1920:1080 -f rawvideo -y $PIPE"; }
SRC=${GATE:-/tmp/scene.mp4}
exec java -cp /tmp/t app.perch.core.Sim ${1:-/tmp/sim} app/src/main/assets/web "exec ffmpeg -v error -re -stream_loop -1 -i $SRC -map 0:v -vf \"scale=1280:720,drawtext=fontfile=$FONT:text='%{localtime\\:%T}':x=24:y=24:fontsize=40:fontcolor=white:box=1:boxcolor=black@0.5\" -c:v libx264 -preset veryfast -tune zerolatency -profile:v baseline -crf 26 -g 15 -keyint_min 15 -sc_threshold 0 -bf 0 -x264-params aud=1 -f h264 - $EXTRA" /tmp/scene.h264
