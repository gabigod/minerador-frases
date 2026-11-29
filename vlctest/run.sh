#!/bin/bash
set -u
cd "$(dirname "$0")"; mkdir -p out; D=${DUR:-300}
echo "=== versoes"; vlc --version 2>/dev/null | head -1; ffmpeg -version | head -1
# audio: clique de 1 kHz (50 ms) a cada 1,000 s, estereo 48 kHz
python3 - <<PY
import numpy as np, wave
sr=48000; D=$D; x=np.zeros(sr*D,dtype=np.float32)
t=np.arange(int(0.05*sr))/sr
for k in range(D):
    s=k*sr; x[s:s+len(t)]+=0.8*np.sin(2*np.pi*1000*t)
x+=0.003*np.random.randn(len(x)).astype(np.float32)
y=(np.clip(x,-1,1)*32767).astype('<i2'); st=np.repeat(y[:,None],2,axis=1)
w=wave.open('out/clicks.wav','wb'); w.setnchannels(2); w.setsampwidth(2); w.setframerate(sr); w.writeframes(st.tobytes()); w.close()
PY
ffmpeg -loglevel error -y -f lavfi -i testsrc=s=320x180:r=24000/1001:d=$D -c:v libx264 -preset ultrafast out/v.mp4
vlc_run(){ # nome  sout-transcode  mux  [opcoes extras do cvlc]
  name=$1; tr=$2; shift 2; extra="$*"
  s=$(date +%s)
  cvlc -I dummy out/$SRC --no-sout-video --no-sout-spu $extra --sout "#transcode{vcodec=none,scodec=none,$tr}:std{access=file,mux=wav,dst=out/$name.wav}" --sout-keep vlc://quit >out/$name.log 2>&1
  e=$(date +%s); echo; echo "--- $name | transcode{$tr} $extra | $((e-s))s"
  [ -f out/$name.wav ] && python3 analyze.py out/$name.wav 0.0 1.0 || { echo "  FALHOU"; tail -3 out/$name.log; }
}
mk(){ ffmpeg -loglevel error -y -i out/v.mp4 -i out/clicks.wav -map 0:v -map 1:a -c:v copy $2 out/$1.mkv; }
mk aac "-c:a aac -b:a 128k"; mk ac3 "-c:a ac3 -b:a 192k"; mk eac3 "-c:a eac3 -b:a 384k -ac 6"
for SRC_N in aac ac3 eac3; do
  SRC=$SRC_N.mkv; echo; echo "################ $SRC_N (${D}s)"
  vlc_run ${SRC_N}_A  "acodec=s16l,channels=1,samplerate=22050"
  vlc_run ${SRC_N}_B  "acodec=s16l,channels=1,samplerate=48000"
  vlc_run ${SRC_N}_C  "acodec=s16l,channels=1,samplerate=44100"
  vlc_run ${SRC_N}_D  "acodec=s16l,channels=2,samplerate=22050"
  vlc_run ${SRC_N}_E  "acodec=s16l"
  vlc_run ${SRC_N}_F  "acodec=s16l,channels=1,samplerate=22050" --audio-resampler=soxr
  vlc_run ${SRC_N}_G  "acodec=s16l,channels=1,samplerate=22050" --audio-resampler=speex_resampler
  vlc_run ${SRC_N}_H  "acodec=fl32,channels=1,samplerate=22050"
  vlc_run ${SRC_N}_I  "acodec=s16l,channels=1,samplerate=22050,audio-sync"
  vlc_run ${SRC_N}_J  "acodec=s16l,channels=1,samplerate=22050" --no-sout-transcode-high-priority --sout-mux-caching=0
done
