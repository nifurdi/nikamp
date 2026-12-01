import os, sys, inspect, resource, subprocess, json, traceback
os.makedirs("out", exist_ok=True)
rep = open("out/probe.txt", "w")
def log(*a):
    s = " ".join(str(x) for x in a); print(s, flush=True); rep.write(s + "\n"); rep.flush()
# 1) vrh memorije postojećeg modela (zaseban proces)
code = r'''
import numpy as np, onnxruntime as ort, resource, sys
from huggingface_hub import hf_hub_download
so = ort.SessionOptions(); so.enable_cpu_mem_arena = False; so.enable_mem_pattern = False; so.intra_op_num_threads = int(sys.argv[2])
s = ort.InferenceSession(sys.argv[1], so, providers=["CPUExecutionProvider"])
print("after load MB", resource.getrusage(resource.RUSAGE_SELF).ru_maxrss/1024)
n = s.get_inputs()[0].shape[-1]
s.run(None, {"mix": np.random.randn(1, 2, n).astype(np.float32) * 0.1})
print("after run MB", resource.getrusage(resource.RUSAGE_SELF).ru_maxrss/1024)
'''
open("/tmp/m.py", "w").write(code)
small = "out/htdemucs_small.onnx"
if os.path.exists(small):
    for th in (1, 4):
        r = subprocess.run([sys.executable, "/tmp/m.py", small, str(th)], capture_output=True, text=True)
        log("small threads", th, r.stdout.strip().replace("\n", " | "), r.stderr[-300:])
# 2) što nudi demucs-onnx za izvoz
try:
    import demucs_onnx, demucs_onnx.export as ex
    log("demucs_onnx", getattr(demucs_onnx, "__version__", "?"))
    log("export_to_onnx", inspect.signature(ex.export_to_onnx))
    for name in dir(ex):
        log("  ", name)
    pkg = os.path.dirname(ex.__file__)
    for root, _, files in os.walk(pkg):
        for f in files:
            if f.endswith(".py"):
                p = os.path.join(root, f)
                log("===== %s =====" % p)
                log(open(p).read())
except Exception:
    log(traceback.format_exc())
rep.close()
