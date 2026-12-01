"""Priprema AI modela za nikamp: skida HTDemucs ONNX, smanjuje ga (int8) i mjeri točnost."""
import os, time, json, traceback
import numpy as np
os.makedirs("out", exist_ok=True)
rep = open("out/report.txt", "w")
def log(*a):
    s = " ".join(str(x) for x in a); print(s); rep.write(s + "\n"); rep.flush()
try:
    import onnx, onnxruntime as ort
    from huggingface_hub import hf_hub_download, list_repo_files
    repo = "StemSplitio/htdemucs-onnx"
    log("files:", list_repo_files(repo))
    m = hf_hub_download(repo, "htdemucs.onnx")
    try:
        inf = hf_hub_download(repo, "infer.py")
        log("===== infer.py =====\n" + open(inf).read() + "\n===== end infer.py =====")
    except Exception as e:
        log("no infer.py", e)
    log("fp32 size MB", os.path.getsize(m) / 1e6)
    s32 = ort.InferenceSession(m, providers=["CPUExecutionProvider"])
    for i in s32.get_inputs(): log("input", i.name, i.shape, i.type)
    for o in s32.get_outputs(): log("output", o.name, o.shape, o.type)

    from onnxruntime.quantization import quantize_dynamic, QuantType
    q = "out/htdemucs_q8.onnx"
    quantize_dynamic(m, q, weight_type=QuantType.QInt8, per_channel=True,
                     op_types_to_quantize=["MatMul", "Gemm", "Conv"])
    log("q8 size MB", os.path.getsize(q) / 1e6)
    sq = ort.InferenceSession(q, providers=["CPUExecutionProvider"])

    import librosa
    y, sr = librosa.load(librosa.ex("fishin"), sr=44100, mono=False)
    if y.ndim == 1: y = np.stack([y, y])
    L = int(s32.get_inputs()[0].shape[-1]) if isinstance(s32.get_inputs()[0].shape[-1], int) else 343980
    seg = y[:, 44100 * 5: 44100 * 5 + L].astype(np.float32)
    ref = seg.mean(0); mean, std = ref.mean(), ref.std() + 1e-8
    x = ((seg - mean) / std)[None]
    name = s32.get_inputs()[0].name
    t = time.time(); o32 = s32.run(None, {name: x})[0]; t32 = time.time() - t
    t = time.time(); oq = sq.run(None, {name: x})[0]; tq = time.time() - t
    log("output shape", o32.shape, "time fp32 %.2fs q8 %.2fs" % (t32, tq))
    stems = ["drums", "bass", "other", "vocals"]
    for i, st in enumerate(stems):
        a = o32[0, i]; b = oq[0, i]
        sdr = 10 * np.log10((a ** 2).sum() / (((a - b) ** 2).sum() + 1e-12))
        log("stem %-7s q8-vs-fp32 SDR %.1f dB   energy share %.2f" % (st, sdr, (a ** 2).sum() / (o32[0] ** 2).sum()))
    recon = o32[0].sum(0) * std + mean
    log("fp32 reconstruction SDR vs mix %.1f dB" % (10 * np.log10((seg ** 2).sum() / (((seg - recon) ** 2).sum() + 1e-12))))
    recq = oq[0].sum(0) * std + mean
    log("q8 reconstruction SDR vs mix %.1f dB" % (10 * np.log10((seg ** 2).sum() / (((seg - recq) ** 2).sum() + 1e-12))))
    # pokus: jedna dretva (kao slabiji mobitel)
    so = ort.SessionOptions(); so.intra_op_num_threads = 1
    s1 = ort.InferenceSession(q, so, providers=["CPUExecutionProvider"])
    t = time.time(); s1.run(None, {name: x}); log("q8 single-thread %.2fs per 7.8s segment" % (time.time() - t))
    log("opset", [(op.domain, op.version) for op in onnx.load(q, load_external_data=False).opset_import])
    ops = sorted({n.op_type for n in onnx.load(q, load_external_data=False).graph.node}); log("ops", ops)
except Exception:
    log(traceback.format_exc())
rep.close()
