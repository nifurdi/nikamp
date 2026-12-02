"""6-dijelni HTDemucs (bubnjevi, bas, ostalo, vokal, gitara, klavir) za nikamp.
DFT tablice postaju ulazi (aplikacija ih računa), težine fp16, pa unaprijed optimiziran graf."""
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
from huggingface_hub import hf_hub_download, list_repo_files
from prepare_tables import make_tables

def lite(src, dst):
    model = onnx.load(src); g = model.graph
    keep = []
    for nd in g.node:
        if nd.op_type == "Constant" and len(nd.attribute) == 1 and nd.attribute[0].name == "value":
            t = nd.attribute[0].t; t.name = nd.output[0]; g.initializer.append(t)
        else: keep.append(nd)
    del g.node[:]; g.node.extend(keep)
    tabs = make_tables(); ren = {}; inits = []
    for init in list(g.initializer):
        arr = numpy_helper.to_array(init)
        if arr.dtype == np.float32 and arr.shape == (2049, 1, 4096):
            best = min(tabs, key=lambda k: np.abs(tabs[k] - arr).max())
            log("tablica", init.name, "->", best, "razlika %.1e" % np.abs(tabs[best] - arr).max())
            ren[init.name] = best; continue
        inits.append(init)
    for nd in g.node:
        for i, x in enumerate(nd.input):
            if x in ren: nd.input[i] = ren[x]
    for new in sorted(set(ren.values())):
        g.input.append(helper.make_tensor_value_info(new, TensorProto.FLOAT, [2049, 1, 4096]))
    final, casts = [], []
    for init in inits:
        arr = numpy_helper.to_array(init)
        if arr.dtype == np.float32 and arr.size >= 1024:
            final.append(numpy_helper.from_array(arr.astype(np.float16), init.name + "__f16"))
            casts.append(helper.make_node("Cast", [init.name + "__f16"], [init.name], to=TensorProto.FLOAT))
        else: final.append(init)
    del g.initializer[:]; g.initializer.extend(final)
    nodes = casts + list(g.node); del g.node[:]; g.node.extend(nodes)
    onnx.save(model, dst)

def optimize(src, dst, level):
    so = ort.SessionOptions(); so.graph_optimization_level = level; so.optimized_model_filepath = dst
    ort.InferenceSession(src, so, providers=["CPUExecutionProvider"])

MEM = r'''
import numpy as np, onnxruntime as ort, resource, sys, time
sys.path.insert(0, "tools/model")
from prepare_tables import make_tables
so = ort.SessionOptions(); so.graph_optimization_level = ort.GraphOptimizationLevel.ORT_DISABLE_ALL
so.enable_cpu_mem_arena = False; so.enable_mem_pattern = False; so.intra_op_num_threads = 4
t = time.time(); s = ort.InferenceSession(sys.argv[1], so, providers=["CPUExecutionProvider"]); tl = time.time() - t
a = resource.getrusage(resource.RUSAGE_SELF).ru_maxrss // 1024
x = np.load("out/seg.npy"); feeds = {"mix": x}; feeds.update(make_tables())
t = time.time(); o = s.run(None, feeds)[0]; tr = time.time() - t
b = resource.getrusage(resource.RUSAGE_SELF).ru_maxrss // 1024
np.save(sys.argv[2], o)
print("datoteka %.0f MB, učitavanje %d MB %.1fs, rad %d MB %.1fs" % (__import__("os").path.getsize(sys.argv[1]) / 1e6, a, tl, b, tr))
'''
if __name__ == "__main__":
    try:
        log("onnxruntime", ort.__version__)
        repo = "StemSplitio/htdemucs-6s-onnx"
        files = list_repo_files(repo); log("files", files)
        name = [f for f in files if f.endswith(".onnx") and "fp16" not in f][0]
        src = hf_hub_download(repo, name)
        s0 = ort.InferenceSession(src, providers=["CPUExecutionProvider"])
        for i in s0.get_inputs(): log("ulaz", i.name, i.shape)
        for o in s0.get_outputs(): log("izlaz", o.name, o.shape)
        try:
            inf = hf_hub_download(repo, "infer.py"); txt = open(inf).read()
            for line in txt.splitlines():
                if "SOURCES" in line or "sources" in line.lower() and "=" in line: log("infer:", line.strip())
        except Exception as e: log("infer.py", e)
        import librosa
        y, sr = librosa.load(librosa.ex("fishin"), sr=44100, mono=False)
        if y.ndim == 1: y = np.stack([y, y])
        np.save("out/seg.npy", y[:, 44100 * 5: 44100 * 5 + 343980].astype(np.float32)[None])
        ref = s0.run(None, {"mix": np.load("out/seg.npy")})[0]; del s0
        lite(src, "out/htdemucs6_lite.onnx")
        optimize("out/htdemucs6_lite.onnx", "out/htdemucs6_basic.onnx", ort.GraphOptimizationLevel.ORT_ENABLE_BASIC)
        optimize("out/htdemucs6_lite.onnx", "out/htdemucs6_ext.onnx", ort.GraphOptimizationLevel.ORT_ENABLE_EXTENDED)
        open("/tmp/mem.py", "w").write(MEM)
        for f in ("htdemucs6_lite", "htdemucs6_basic", "htdemucs6_ext"):
            r = subprocess.run([sys.executable, "/tmp/mem.py", "out/%s.onnx" % f, "/tmp/%s.npy" % f], capture_output=True, text=True)
            log(f, r.stdout.strip(), r.stderr[-300:] if r.returncode else "")
            if r.returncode == 0:
                o = np.load("/tmp/%s.npy" % f)
                log("   SDR po dijelu vs original:", ["%.0f" % (10 * np.log10((ref[0, i] ** 2).sum() / (((ref[0, i] - o[0, i]) ** 2).sum() + 1e-12))) for i in range(ref.shape[1])])
        log("udio energije po dijelu:", ["%.2f" % ((ref[0, i] ** 2).sum() / (ref[0] ** 2).sum()) for i in range(ref.shape[1])])
    except Exception:
        log(traceback.format_exc())
    rep.close()
