import lldb
from collections import Counter

def __lldb_init_module(debugger, internal_dict):
    debugger.HandleCommand('command script add -f frames.frames frames')

def frames(debugger, command, result, internal_dict):
    process = debugger.GetSelectedTarget().GetProcess()
    thread = process.GetSelectedThread()
    print("stop reason:", thread.GetStopDescription(200))
    n = thread.GetNumFrames()
    print("frames:", n)
    sps = [thread.GetFrameAtIndex(i).GetSP() for i in range(n)]
    print("stack used (bytes) from frame 0 to last:", sps[-1] - sps[0])
    counts = Counter()
    sizes = Counter()
    for i in range(n):
        f = thread.GetFrameAtIndex(i)
        name = (f.GetFunctionName() or "?")[:160]
        counts[name] += 1
        if i + 1 < n:
            sizes[name] += sps[i + 1] - sps[i]
    for name, c in counts.most_common(25):
        print("%5d x %8d bytes total  %s" % (c, sizes[name], name))
    for i in range(min(n, 60)):
        f = thread.GetFrameAtIndex(i)
        size = sps[i + 1] - sps[i] if i + 1 < n else 0
        print("#%d sp=%x frame=%d %s" % (i, sps[i], size, (f.GetFunctionName() or "?")[:200]))
