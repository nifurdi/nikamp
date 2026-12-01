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
    for init in list(g.initializer):
        arr = numpy_helper.to_array(init)
        if arr.dtype == np.float32 and arr.ndim == 3 and arr.shape[1] == 1 and arr.shape[2] == 4096 and arr.shape[0] == 2049:
            res = fit_dft(arr[:, 0, :])
            if res is not None and res[4] < 1e-5:
                w0, a_, b_, ks, err = res
                ins, nds = dft_nodes(init.name, arr.shape, w0, a_, b_, ks, 4096)
                new_inits.extend(ins); pre_nodes.extend(nds); replaced += 1
                log("DFT zamijenjen %s rel.err %.2e" % (init.name, err)); continue
            log("NIJE zamijenjen", init.name, None if res is None else res[4])
        new_inits.append(init)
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

    dst = "out/htdemucs_small.onnx"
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
    t = time.time(); o2 = s_new.run(["stems"], {"mix": seg})[0]; t2 = time.time() - t
    log("vrijeme original %.2fs novi %.2fs" % (t1, t2))
    for i, st in enumerate(("drums", "bass", "other", "vocals")):
        a_, b_ = o1[0, i], o2[0, i]
        log("stem %-6s novi-vs-original SDR %.1f dB" % (st, 10 * np.log10((a_ ** 2).sum() / (((a_ - b_) ** 2).sum() + 1e-12))))
    rec = o1[0].sum(0); log("original zbroj-vs-mix SDR %.1f dB" % (10 * np.log10((seg[0] ** 2).sum() / (((seg[0] - rec) ** 2).sum() + 1e-12))))
    np.save("out/test_in.npy", seg); np.save("out/test_out.npy", o1)
except Exception:
    log(traceback.format_exc())
rep.close()
