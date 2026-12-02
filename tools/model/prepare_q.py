"""Pokus: djelomična int8 kvantizacija 6-dijelnog modela. Mjeri brzinu i točnost prema fp32."""
import os, sys, time, subprocess, traceback
import numpy as np
sys.path.insert(0, "tools/model")
os.makedirs("out", exist_ok=True)
rep = open("out/report.txt", "w")
def log(*a):
    s = " ".join(str(x) for x in a); print(s, flush=True); rep.write(s + "\n"); rep.flush()
import onnx
from onnx import numpy_helper, helper, TensorProto
import onnxruntime as ort
from onnxruntime.quantization import quantize_dynamic, QuantType
from huggingface_hub import hf_hub_download
from prepare6 import lite as make_lite  # tablice -> ulazi, ostale float težine -> fp16

RUN = r'''
import numpy as np, onnxruntime as ort, resource, sys, time
sys.path.insert(0, "tools/model")
from prepare_tables import make_tables
so = ort.SessionOptions(); so.graph_optimization_level = ort.GraphOptimizationLevel.ORT_DISABLE_ALL
so.enable_cpu_mem_arena = False; so.enable_mem_pattern = False; so.intra_op_num_threads = 4
s = ort.InferenceSession(sys.argv[1], so, providers=["CPUExecutionProvider"])
feeds = {"mix": np.load("out/seg.npy")}
if len(s.get_inputs()) > 1: feeds.update(make_tables())
s.run(None, feeds)
t = time.time(); o = s.run(None, feeds)[0]; tr = time.time() - t
np.save(sys.argv[2], o)
print("%.2fs  %d MB  datoteka %.0f MB" % (tr, resource.getrusage(resource.RUSAGE_SELF).ru_maxrss // 1024, __import__("os").path.getsize(sys.argv[1]) / 1e6))
'''
try:
    src = hf_hub_download("StemSplitio/htdemucs-6s-onnx", "htdemucs_6s.onnx")
    import librosa
    y, sr = librosa.load(librosa.ex("fishin"), sr=44100, mono=False)
    if y.ndim == 1: y = np.stack([y, y])
    np.save("out/seg.npy", y[:, 44100 * 5: 44100 * 5 + 343980].astype(np.float32)[None])
    open("/tmp/run.py", "w").write(RUN)
    def run(path, tag):
        r = subprocess.run([sys.executable, "/tmp/run.py", path, "/tmp/%s.npy" % tag], capture_output=True, text=True)
        return r.stdout.strip() + (r.stderr[-400:] if r.returncode else "")
    log("fp32 original:", run(src, "ref"))
    ref = np.load("/tmp/ref.npy")
    names = ["bubnjevi", "bas", "ostalo", "vokal", "gitara", "klavir"]
    def cmp(tag):
        o = np.load("/tmp/%s.npy" % tag)
        return " ".join("%s %.0f" % (names[i], 10 * np.log10((ref[0, i] ** 2).sum() / (((ref[0, i] - o[0, i]) ** 2).sum() + 1e-12))) for i in range(6))
    make_lite(src, "out/lite_fp16.onnx"); log("lite fp16:", run("out/lite_fp16.onnx", "lite"), "|", cmp("lite"))
    for ops in (["MatMul"], ["MatMul", "Gemm"], ["Conv"], ["MatMul", "Conv"]):
        tag = "q_" + "_".join(ops)
        try:
            quantize_dynamic(src, "out/%s_full.onnx" % tag, weight_type=QuantType.QInt8, per_channel=True,
                             op_types_to_quantize=ops, extra_options={"MatMulConstBOnly": True})
            make_lite("out/%s_full.onnx" % tag, "out/%s.onnx" % tag)
            log(tag, ":", run("out/%s.onnx" % tag, tag), "|", cmp(tag))
        except Exception:
            log(tag, "greška", traceback.format_exc()[-500:])
except Exception:
    log(traceback.format_exc())
rep.close()
