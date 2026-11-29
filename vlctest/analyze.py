import sys, wave, numpy as np
# uso: analyze.py arquivo.wav inicio_esperado_s intervalo_s
w=wave.open(sys.argv[1]); sr=w.getframerate(); ch=w.getnchannels(); n=w.getnframes()
x=np.frombuffer(w.readframes(n),dtype='<i2').astype(np.float32).reshape(-1,ch).mean(axis=1)/32768.0
dur=n/sr
hop=int(sr*0.005); hs=hop/sr  # segundos reais por janela
env=np.array([np.abs(x[i:i+hop]).max() for i in range(0,len(x)-hop,hop)])
thr=0.3*env.max(); idx=[]; i=0; skip=int(0.5/hs)
while i<len(env):
    if env[i]>thr: idx.append(i*hs); i+=skip
    else: i+=1
idx=np.array(idx); exp0=float(sys.argv[2]); step=float(sys.argv[3])
print(f"  canais={ch} taxa={sr} duracao_wav={dur:.3f}s cliques={len(idx)}")
if len(idx)>2:
    k=np.arange(len(idx)); exp=exp0+k*step; dev=idx-exp
    A=np.vstack([k*step,np.ones(len(k))]).T; slope,inter=np.linalg.lstsq(A,idx,rcond=None)[0]
    pts=[0,len(k)//4,len(k)//2,3*len(k)//4,len(k)-1]
    print("  desvio (s) em 0%,25%,50%,75%,100%: "+"  ".join(f"{dev[p]:+.3f}" for p in pts)+f"   | escala={slope:.6f} (perda {(1-slope)*60:+.3f} s por minuto)")
