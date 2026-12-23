#!/bin/sh
# Runs the real recorder and server on this computer with a fake camera, at http://127.0.0.1:8080
cd "$(dirname "$0")/.."; mkdir -p /tmp/t
javac -nowarn -d /tmp/t app/src/main/java/app/perch/core/*.java test/Sim.java || exit 1
export TZ=${TZ:-Asia/Kolkata}
FONT=$(fc-match -f '%{file}' sans)
exec java -cp /tmp/t app.perch.core.Sim ${1:-/tmp/sim} app/src/main/assets/web "exec ffmpeg -v error -re -stream_loop -1 -i /tmp/scene.mp4 -vf \"drawtext=fontfile=$FONT:text='%{localtime\\:%T}':x=24:y=24:fontsize=40:fontcolor=white:box=1:boxcolor=black@0.5\" -c:v libx264 -preset veryfast -tune zerolatency -profile:v baseline -crf 26 -g 15 -keyint_min 15 -sc_threshold 0 -bf 0 -x264-params aud=1 -f h264 -" /tmp/scene.h264
