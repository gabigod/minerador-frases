import sys, wave, numpy as np
# uso: analyze.py arquivo.wav inicio_esperado_s intervalo_s
w=wave.open(sys.argv[1]); sr=w.getframerate(); ch=w.getnchannels(); n=w.getnframes()
x=np.frombuffer(w.readframes(n),dtype='<i2').astype(np.float32).reshape(-1,ch).mean(axis=1)/32768.0
dur=n/sr
# envelope em janelas de 5 ms
hop=int(sr*0.005); env=np.array([np.abs(x[i:i+hop]).max() for i in range(0,len(x)-hop,hop)])
thr=0.3*env.max()
idx=[]; i=0
while i<len(env):
    if env[i]>thr: idx.append(i*0.005); i+=int(0.5/0.005)   # pula 0,5 s depois de achar um clique
    else: i+=1
idx=np.array(idx)
exp0=float(sys.argv[2]); step=float(sys.argv[3])
k=np.arange(len(idx)); 
# cada clique detectado corresponde ao k-ésimo clique esperado (k=0..)
A=np.vstack([k*step, np.ones(len(k))]).T
slope,inter=np.linalg.lstsq(A,idx,rcond=None)[0] if len(idx)>2 else (float('nan'),float('nan'))
print(f"  canais={ch} taxa={sr} duracao_wav={dur:.3f}s cliques_achados={len(idx)}")
if len(idx)>2:
    print(f"  1o clique em {idx[0]:.3f}s (esperado {exp0:.3f}s) -> deslocamento inicial {idx[0]-exp0:+.3f}s")
    print(f"  ultimo clique em {idx[-1]:.3f}s (esperado {exp0+(len(idx)-1)*step:.3f}s) -> deslocamento final {idx[-1]-(exp0+(len(idx)-1)*step):+.3f}s")
    print(f"  escala (1.0 = sem esticar) = {slope:.6f}  | atraso acumulado em 45 min = {(slope-1)*2700:+.2f}s")
