"""Summarize dumpsys SurfaceFlinger --latency samples: true present cadence and ready->present time."""
import sys, statistics as st
for f in sys.argv[1:]:
    period=None; frames={}
    for line in open(f):
        parts=line.split()
        if len(parts)==1:
            period=int(parts[0]); continue
        if len(parts)!=3: continue
        desired,actual,ready=map(int,parts)
        if actual<=0 or actual>=2**62 or ready<=0 or ready>=2**62: continue
        frames[ready]=(desired,actual)
    if not frames or not period:
        print(f, "no data"); continue
    items=sorted(frames.items())
    acts=[a for _,(d,a) in items]
    # interval histogram in refreshes
    b={}
    for x,y in zip(acts,acts[1:]):
        k=round((y-x)/period); b[k]=b.get(k,0)+1
    n=sum(b.values())
    lat=[(a-r)/1e6 for r,(d,a) in items]
    stride=None
    print(f"{f.split('/')[-1]:34s} frames {len(items):5d}  intervals " +
          "  ".join(f"{k}x {100*v/n:5.1f}%" for k,v in sorted(b.items()) if v/n>=0.001) +
          f"  | ready->present p50 {st.median(lat):5.1f} ms  p95 {sorted(lat)[int(0.95*(len(lat)-1))]:5.1f} ms")
