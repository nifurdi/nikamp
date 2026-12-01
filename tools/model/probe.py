import os, sys, subprocess
os.makedirs("out", exist_ok=True)
rep = open("out/probe.txt", "w")
def log(*a):
    s = " ".join(str(x) for x in a); print(s, flush=True); rep.write(s + "\n"); rep.flush()
code = r'''
import numpy as np, onnxruntime as ort, resource, sys, time
sys.path.insert(0, "tools/model")
from prepare_tables import make_tables
lvl = {"none": ort.GraphOptimizationLevel.ORT_DISABLE_ALL, "basic": ort.GraphOptimizationLevel.ORT_ENABLE_BASIC,
       "ext": ort.GraphOptimizationLevel.ORT_ENABLE_EXTENDED, "all": ort.GraphOptimizationLevel.ORT_ENABLE_ALL}[sys.argv[2]]
so = ort.SessionOptions(); so.graph_optimization_level = lvl
so.enable_cpu_mem_arena = sys.argv[3] == "1"; so.enable_mem_pattern = sys.argv[3] == "1"
so.intra_op_num_threads = 2
if sys.argv[4] == "1": so.add_session_config_entry("session.disable_prepacking", "1")
t = time.time()
s = ort.InferenceSession(sys.argv[1], so, providers=["CPUExecutionProvider"])
a = resource.getrusage(resource.RUSAGE_SELF).ru_maxrss // 1024; tl = time.time() - t
feeds = {"mix": (np.random.randn(1, 2, 343980) * 0.1).astype(np.float32)}
feeds.update(make_tables())
t = time.time(); s.run(None, feeds); tr = time.time() - t
b = resource.getrusage(resource.RUSAGE_SELF).ru_maxrss // 1024
t = time.time(); s.run(None, feeds); tr2 = time.time() - t
print("load %d MB (%.1fs) run %d MB (%.1fs, again %.1fs)" % (a, tl, b, tr, tr2))
'''
open("/tmp/m.py", "w").write(code)
r = subprocess.run([sys.executable, "-c", "import resource,onnxruntime,numpy;print(resource.getrusage(resource.RUSAGE_SELF).ru_maxrss//1024,'MB baseline')"], capture_output=True, text=True)
log("baseline:", r.stdout.strip())
m = "out/htdemucs_lite.onnx"
for lvl in ("none", "basic", "ext", "all"):
    for arena in ("0",):
        for prep in ("0", "1"):
            r = subprocess.run([sys.executable, "/tmp/m.py", m, lvl, arena, prep], capture_output=True, text=True)
            log("opt=%s arena=%s noprepack=%s ->" % (lvl, arena, prep), r.stdout.strip(), r.stderr[-300:] if r.returncode else "")
rep.close()
