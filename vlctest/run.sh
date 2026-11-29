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
run(){ # nome, args de codificacao de audio, offset de entrada do audio (s), expectativa de 1o clique
  name=$1; shift; enc=$1; shift; off=$1; shift; mux=$1
  ffmpeg -loglevel error -y -i out/v.mp4 -itsoffset $off -i out/clicks.wav -map 0:v -map 1:a -c:v copy $enc out/$name.$mux
  echo; echo "##### $name (codec: $enc | audio comeca em ${off}s no arquivo)"
  s=$(date +%s)
  cvlc -I dummy out/$name.$mux --no-sout-video --no-sout-spu --sout "#transcode{vcodec=none,scodec=none,acodec=s16l,channels=1,samplerate=22050}:std{access=file,mux=wav,dst=out/$name.vlc.wav}" --sout-keep vlc://quit >out/$name.log 2>&1
  e=$(date +%s); echo "  VLC levou $((e-s))s para converter ${D}s de video (se for ~${D}s, o VLC converte em tempo real)"
  [ -f out/$name.vlc.wav ] && python3 analyze.py out/$name.vlc.wav $(python3 -c "print(0.0+$off)") 1.0 || { echo "  FALHOU"; tail -5 out/$name.log; }
  # referencia: ffmpeg -> mp3 (o que voce faz por fora)
  ffmpeg -loglevel error -y -i out/$name.$mux -vn -c:a libmp3lame -q:a 4 out/$name.ff.mp3 && ffmpeg -loglevel error -y -i out/$name.ff.mp3 -ac 1 -ar 22050 out/$name.ff.wav && { echo "  [referencia ffmpeg->mp3]"; python3 analyze.py out/$name.ff.wav 0.0 1.0; }
}
run aac_mkv  "-c:a aac -b:a 128k" 0 mkv
run aac_off  "-c:a aac -b:a 128k" 0.5 mkv
run ac3_mkv  "-c:a ac3 -b:a 192k" 0 mkv
run eac3_mkv "-c:a eac3 -b:a 192k" 0 mkv
run eac3_6ch "-c:a eac3 -b:a 384k -ac 6" 0 mkv
run flac_mkv "-c:a flac" 0 mkv
run opus_mkv "-c:a libopus -b:a 96k" 0 mkv
run aac_mp4  "-c:a aac -b:a 128k" 0 mp4
