import numpy as np
sr=44100;T=16;n=sr*T;t=np.arange(n)/sr;rng=np.random.default_rng(1)
def pan(x,p): return np.stack([x*np.sqrt(1-p),x*np.sqrt(p)])  # p=0.5 center
S={}
kick=np.zeros(n);snare=np.zeros(n);hat=np.zeros(n);bass=np.zeros(n);gtr=np.zeros(n);keys=np.zeros(n);voc=np.zeros(n)
beat=sr//2
noise=rng.standard_normal(n)
from numpy.fft import rfft,irfft
def bp(x,lo,hi):
    X=rfft(x);f=np.fft.rfftfreq(len(x),1/sr);X[(f<lo)|(f>hi)]=0;return irfft(X,len(x))
nz_snare=bp(rng.standard_normal(sr),1000,7000);nz_hat=bp(rng.standard_normal(sr),7000,16000)
for b in range(T*2):
    s0=b*beat
    m=np.arange(min(int(0.3*sr),n-s0));tt=m/sr
    if b%2==0:
        f=50+70*np.exp(-tt*30);ph=2*np.pi*np.cumsum(f)/sr;kick[s0:s0+len(m)]+=np.sin(ph)*np.exp(-tt*12)
    else:
        snare[s0:s0+len(m)]+=nz_snare[:len(m)]*np.exp(-tt*25)*0.6+np.sin(2*np.pi*190*tt)*np.exp(-tt*30)*0.5
    for h8 in (0,beat//2):
        mm=np.arange(min(int(0.1*sr),n-s0-h8));hat[s0+h8:s0+h8+len(mm)]+=nz_hat[:len(mm)]*np.exp(-mm/sr*60)*0.4
roots=[82.4,110,73.4,98]
chords=[[164.8,207.6,246.9],[220,277.2,329.6],[146.8,185,220],[196,246.9,293.7]]
for b in range(T*2):
    bar=(b//4)%4;s0=b*beat
    for e8 in (0,beat//2):
        m=np.arange(min(beat//2,n-s0-e8));tt=m/sr;f=roots[bar]
        saw=sum(np.sin(2*np.pi*f*k*tt)/k for k in range(1,6))
        bass[s0+e8:s0+e8+len(m)]+=saw*np.minimum(1,tt*200)*np.exp(-tt*3)*0.6
    m=np.arange(min(int(0.8*sr),n-s0));tt=m/sr
    for i,f in enumerate(chords[bar]):
        d=int(i*0.01*sr);mm=m[:len(m)-d]
        gtr[s0+d:s0+d+len(mm)]+=sum(np.sin(2*np.pi*f*k*mm/sr+k)/k**1.2 for k in range(1,7))*np.exp(-mm/sr*5)*0.25
    if b%4==0:
        m=np.arange(min(int(1.9*sr),n-s0));tt=m/sr
        for f in chords[bar]:
            keys[s0:s0+len(m)]+=sum(np.sin(2*np.pi*2*f*k*tt)/k**2 for k in range(1,4))*0.12*np.minimum(1,tt*20)
# vocal: non repeating melody
notes=rng.integers(0,8,size=64);scale=[220,246.9,261.6,293.7,329.6,349.2,392,440]
for i in range(64):
    s0=int(i*0.25*sr)
    if (i//8)%2==1 and i%8>5: continue
    m=np.arange(int(0.25*sr));tt=m/sr;f0=scale[notes[i]]
    ph=2*np.pi*np.cumsum(f0*(1+0.012*np.sin(2*np.pi*5.5*(tt+i))))/sr
    env=np.minimum(1,tt*40)*np.minimum(1,(0.25-tt)*40)
    voc[s0:s0+len(m)]+=sum(np.sin(k*ph)*(1/k)*(1.5 if 2<=k<=4 else 1) for k in range(1,10))*env*0.35
S['vocal']=pan(voc,0.5);S['guitar']=pan(gtr,0.2)+pan(keys,0.75);S['bass']=pan(bass,0.5)
S['kick']=pan(kick*2,0.5);S['snare']=pan(snare*4,0.5);S['cymbals']=pan(hat*3,0.6)
mix=sum(S.values());sc=20000/np.abs(mix).max()
np.savez('stems.npz',mix=mix*sc,**{k:v*sc for k,v in S.items()})
print({k:round(float(np.sqrt((v*sc)**2).mean()),1) for k,v in S.items()})
