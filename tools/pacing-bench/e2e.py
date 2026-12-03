"""Decode-done -> actual present, by matching app HHFRAME lines to SurfaceFlinger actual present times."""
import sys, bisect, statistics as st
def load_sf(f):
    P=None; fr={}
    for l in open(f):
        p=l.split()
        if len(p)==1: P=int(p[0]); continue
        if len(p)!=3: continue
        d,a,r=map(int,p)
        if 0<a<2**62 and 0<r<2**62: fr[r]=a
    readies=sorted(fr); return P, readies, [fr[r] for r in readies], sorted(set(fr.values()))
for base in sys.argv[1:]:
    P, readies, acts_by_ready, acts = load_sf(base+'.sf')
    lat=[]
    for l in open(base+'.log', errors='replace'):
        if 'HHFRAME' not in l: continue
        kind, done, ts = l.split('HHFRAME ')[1].split()[:3]; done=int(done); ts=int(ts)
        if kind=='slot':
            i=bisect.bisect_left(acts, ts + P//4)
            if i < len(acts) and acts[i]-ts < 4*P: lat.append((acts[i]-done)/1e6)
        else:  # queue: released at ts; SF ready ~ release
            i=bisect.bisect_left(readies, ts)
            best=None
            for j in (i-1,i):
                if 0<=j<len(readies) and abs(readies[j]-ts) < 3_000_000: best=j
            if best is not None: lat.append((acts_by_ready[best]-done)/1e6)
    if lat:
        lat.sort()
        print(f"{base.split('/')[-1]:22s} matched {len(lat):5d}  decode-done -> on screen  p50 {lat[len(lat)//2]:5.1f} ms  p95 {lat[int(.95*(len(lat)-1))]:5.1f} ms")
    else:
        print(base, "no matches")
