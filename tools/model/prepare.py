"""Priprema AI modela za nikamp.

HTDemucs ONNX (StemSplitio, MIT) sadrži velike DFT tablice (sinus/kosinus) za STFT/iSTFT.
Njih zamjenjujemo malim podgrafom koji ih izračuna pri učitavanju, a ostale težine
spremamo kao fp16 (računanje ostaje fp32). Zatim provjeravamo da su izlazi isti kao original.
"""
import os, time, traceback
import numpy as np
os.makedirs("out", exist_ok=True)
rep = open("out/report.txt", "w")
def log(*a):
    s = " ".join(str(x) for x in a); print(s, flush=True); rep.write(s + "\n"); rep.flush()

import onnx
from onnx import numpy_helper, helper, TensorProto
import onnxruntime as ort
from huggingface_hub import hf_hub_download

def fit_dft(W):
    """W[r, n] = a_r*hann[n]*cos(2*pi*r*n/N) + b_r*hann[n]*sin(2*pi*r*n/N) (periodični Hann)."""
    R, N = W.shape
    if R != N // 2 + 1: return None
    n = np.arange(N)
    w0 = 0.5 - 0.5 * np.cos(2 * np.pi * n / N)
    ks = np.arange(R, dtype=np.int64)
    a = np.zeros(R); b = np.zeros(R); err = 0.0
    W = W.astype(np.float64)
    for r in range(R):
        ph = 2 * np.pi * ((r * n) % N) / N
        A = np.stack([w0 * np.cos(ph), w0 * np.sin(ph)], 1)
        coef, *_ = np.linalg.lstsq(A, W[r], rcond=None)
        a[r], b[r] = coef
        e = np.abs(A @ coef - W[r]).max() / (np.abs(W).max() + 1e-12)
        err = max(err, e)
    return w0.astype(np.float32), a.astype(np.float32), b.astype(np.float32), ks, err

def make_tables():
    """Iste tablice kao u aplikaciji (Separator.kt): periodični Hann × cos/sin, faktori 1/64 i 1/32."""
    N = 4096; R = 2049
    n = np.arange(N); r = np.arange(R)[:, None]
    hann = (0.5 - 0.5 * np.cos(2 * np.pi * n / N))[None, :]
    ph = 2 * np.pi * ((r * n) % N) / N
    edge = np.ones((R, 1)); edge[1:-1] = 2.0
    t = {
        "stft_cos": hann * np.cos(ph) / 64,
        "stft_sin": -hann * np.sin(ph) / 64,
        "istft_cos": hann * np.cos(ph) * edge / 64,
        "istft_sin": -hann * np.sin(ph) * edge / 64,
    }
    return {k: v.astype(np.float32)[:, None, :] for k, v in t.items()}

def dft_nodes(name, shape, w0, a, b, ks, N):
    """Podgraf koji izračuna tablicu s imenom `name` i oblikom `shape`."""
    p = name.replace("/", "_").replace(".", "_") + "__gen"
    inits = [
        numpy_helper.from_array(ks.reshape(-1, 1), p + "_k"),
        numpy_helper.from_array(np.arange(N, dtype=np.int64).reshape(1, -1), p + "_n"),
        numpy_helper.from_array(np.array(N, dtype=np.int64), p + "_N"),
        numpy_helper.from_array(np.array(2 * np.pi / N, dtype=np.float32), p + "_s"),
        numpy_helper.from_array(w0.reshape(1, -1), p + "_w0"),
        numpy_helper.from_array(a.reshape(-1, 1), p + "_a"),
        numpy_helper.from_array(b.reshape(-1, 1), p + "_b"),
        numpy_helper.from_array(np.array(shape, dtype=np.int64), p + "_shape"),
    ]
    nodes = [
        helper.make_node("Mul", [p + "_k", p + "_n"], [p + "_kn"]),
        helper.make_node("Mod", [p + "_kn", p + "_N"], [p + "_m"], fmod=0),
        helper.make_node("Cast", [p + "_m"], [p + "_mf"], to=TensorProto.FLOAT),
        helper.make_node("Mul", [p + "_mf", p + "_s"], [p + "_ph"]),
        helper.make_node("Cos", [p + "_ph"], [p + "_cos"]),
        helper.make_node("Sin", [p + "_ph"], [p + "_sin"]),
        helper.make_node("Mul", [p + "_a", p + "_w0"], [p + "_aw"]),
        helper.make_node("Mul", [p + "_b", p + "_w0"], [p + "_bw"]),
        helper.make_node("Mul", [p + "_aw", p + "_cos"], [p + "_c1"]),
        helper.make_node("Mul", [p + "_bw", p + "_sin"], [p + "_s1"]),
        helper.make_node("Add", [p + "_c1", p + "_s1"], [p + "_flat"]),
        helper.make_node("Reshape", [p + "_flat", p + "_shape"], [name]),
    ]
    return inits, nodes

try:
    repo = "StemSplitio/htdemucs-onnx"
    src = hf_hub_download(repo, "htdemucs.onnx")
    model = onnx.load(src)
    g = model.graph
    log("original MB", os.path.getsize(src) / 1e6, "initializers", len(g.initializer))

    # Constant čvorovi -> initializeri (da ih sve obradimo jednako)
    keep = []
    for nd in g.node:
        if nd.op_type == "Constant" and len(nd.attribute) == 1 and nd.attribute[0].name == "value":
            t = nd.attribute[0].t; t.name = nd.output[0]; g.initializer.append(t)
        else:
            keep.append(nd)
    del g.node[:]; g.node.extend(keep)

    sizes = sorted(((numpy_helper.to_array(i).nbytes, i.name, list(i.dims)) for i in g.initializer), reverse=True)
    for s in sizes[:12]: log("init %.1f MB %s %s" % (s[0] / 1e6, s[1], s[2]))

    new_inits, pre_nodes, replaced = [], [], 0
    RENAME = {}
    for init in list(g.initializer):
        arr = numpy_helper.to_array(init)
        if arr.dtype == np.float32 and arr.ndim == 3 and arr.shape == (2049, 1, 4096):
            res = fit_dft(arr[:, 0, :])
            log("DFT", init.name, "a[0..2]", res[1][:3], "a[-1]", res[1][-1], "b[1]", res[2][1], "err %.2e" % res[4])
            kind = ("stft" if "real_stft" in init.name else "istft") + ("_cos" if abs(res[1][1]) > abs(res[2][1]) else "_sin")
            RENAME[init.name] = kind
            replaced += 1
            continue
        new_inits.append(init)
    # tablice postaju ulazi modela: aplikacija ih izračuna i preda
    for nd in g.node:
        for i, x in enumerate(nd.input):
            if x in RENAME: nd.input[i] = RENAME[x]
    for old, new in RENAME.items():
        g.input.append(helper.make_tensor_value_info(new, TensorProto.FLOAT, [2049, 1, 4096]))
    del g.initializer[:]; g.initializer.extend(new_inits)

    # ostale velike float težine -> fp16 + Cast
    final_inits, cast_nodes = [], []
    for init in list(g.initializer):
        arr = numpy_helper.to_array(init)
        if arr.dtype == np.float32 and arr.size >= 1024 and not init.name.endswith(("_w0", "_a", "_b")):
            h = numpy_helper.from_array(arr.astype(np.float16), init.name + "__f16")
            final_inits.append(h)
            cast_nodes.append(helper.make_node("Cast", [init.name + "__f16"], [init.name], to=TensorProto.FLOAT))
        else:
            final_inits.append(init)
    del g.initializer[:]; g.initializer.extend(final_inits)
    nodes = cast_nodes + pre_nodes + list(g.node)
    del g.node[:]; g.node.extend(nodes)
    log("DFT tablica zamijenjeno:", replaced)

    dst = "out/htdemucs_lite.onnx"
    onnx.save(model, dst)
    log("novi MB", os.path.getsize(dst) / 1e6)

    # provjera: isti izlazi kao original
    so = ort.SessionOptions(); so.graph_optimization_level = ort.GraphOptimizationLevel.ORT_ENABLE_ALL
    s_ref = ort.InferenceSession(src, so, providers=["CPUExecutionProvider"])
    t = time.time(); s_new = ort.InferenceSession(dst, so, providers=["CPUExecutionProvider"]); log("učitavanje %.1fs" % (time.time() - t))
    import librosa
    y, sr = librosa.load(librosa.ex("fishin"), sr=44100, mono=False)
    if y.ndim == 1: y = np.stack([y, y])
    seg = y[:, 44100 * 5: 44100 * 5 + 343980].astype(np.float32)[None]
    t = time.time(); o1 = s_ref.run(["stems"], {"mix": seg})[0]; t1 = time.time() - t
    feeds = {"mix": seg}
    feeds.update(make_tables())
    for k, v in make_tables().items():
        pass
    t = time.time(); o2 = s_new.run(["stems"], feeds)[0]; t2 = time.time() - t
    log("vrijeme original %.2fs novi %.2fs" % (t1, t2))
    for i, st in enumerate(("drums", "bass", "other", "vocals")):
        a_, b_ = o1[0, i], o2[0, i]
        log("stem %-6s novi-vs-original SDR %.1f dB" % (st, 10 * np.log10((a_ ** 2).sum() / (((a_ - b_) ** 2).sum() + 1e-12))))
    rec = o1[0].sum(0); log("original zbroj-vs-mix SDR %.1f dB" % (10 * np.log10((seg[0] ** 2).sum() / (((seg[0] - rec) ** 2).sum() + 1e-12))))
    # usporedba tablica iz formule s originalnima
    orig = {RENAME[i.name]: numpy_helper.to_array(i)[:, 0, :] for i in onnx.load(src).graph.initializer if i.name in RENAME}
    if not orig:
        m0 = onnx.load(src)
        for nd in m0.graph.node:
            if nd.op_type == "Constant" and nd.output[0] in RENAME:
                orig[RENAME[nd.output[0]]] = numpy_helper.to_array(nd.attribute[0].t)[:, 0, :]
    mt = make_tables()
    for k in orig: log("tablica %s max razlika %.2e" % (k, np.abs(orig[k] - mt[k][:, 0, :]).max()))
    # vrh memorije u zasebnom procesu
    import subprocess, sys
    code = """
import numpy as np, onnxruntime as ort, resource, sys
sys.path.insert(0, 'tools/model')
so = ort.SessionOptions(); so.enable_cpu_mem_arena = False; so.enable_mem_pattern = False; so.intra_op_num_threads = 2
s = ort.InferenceSession(sys.argv[1], so, providers=['CPUExecutionProvider'])
print('load', resource.getrusage(resource.RUSAGE_SELF).ru_maxrss // 1024, 'MB')
feeds = {'mix': (np.random.randn(1, 2, 343980) * 0.1).astype(np.float32)}
if sys.argv[2] == '1':
    from prepare_tables import make_tables
    feeds.update(make_tables())
s.run(None, feeds)
print('run', resource.getrusage(resource.RUSAGE_SELF).ru_maxrss // 1024, 'MB')
"""
    open("/tmp/mem.py", "w").write(code)
    for path, tb in ((src, "0"), (dst, "1")):
        r = subprocess.run([sys.executable, "/tmp/mem.py", path, tb], capture_output=True, text=True)
        log("memorija", os.path.basename(path), r.stdout.strip().replace("\n", " | "), r.stderr[-200:] if r.returncode else "")
except Exception:
    log(traceback.format_exc())
rep.close()
