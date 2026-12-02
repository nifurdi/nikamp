# v2
"""Pomaže li Wienerovo pročišćavanje nakon AI razdvajanja? Mjeri na probnoj pjesmi s poznatim dijelovima."""
import os, sys, time, subprocess
import numpy as np
sys.path.insert(0, "tools/model")
os.makedirs("out", exist_ok=True)
rep = open("out/probe.txt", "w")
def log(*a):
    s = " ".join(str(x) for x in a); print(s, flush=True); rep.write(s + "\n"); rep.flush()
import traceback
try:
    subprocess.run([sys.executable, "tools/model/gen_song.py"], check=True)
    d = np.load("stems.npz")
    mix = (d["mix"] / 32768).astype(np.float32)
    truth = {"drums": d["kick"] + d["snare"] + d["cymbals"], "bass": d["bass"], "vocals": d["vocal"], "guitar": d["guitar"]}
    truth = {k: v / 32768 for k, v in truth.items()}
    import onnxruntime as ort
    from prepare_tables import make_tables
    so = ort.SessionOptions(); so.graph_optimization_level = ort.GraphOptimizationLevel.ORT_DISABLE_ALL; so.intra_op_num_threads = 4
    s = ort.InferenceSession("out/htdemucs6_lite.onnx", so, providers=["CPUExecutionProvider"])
    tabs = make_tables(); SEG = 343980
    x = mix[:, :SEG][None]
    t = time.time(); y = s.run(None, dict(mix=x, **tabs))[0][0]; log("model %.1fs" % (time.time() - t))
    names = ["drums", "bass", "other", "vocals", "guitar", "piano"]
    def sdr(r, e): return 10 * np.log10((r ** 2).sum() / (((r - e) ** 2).sum() + 1e-12))
    def report(tag, Y):
        sl = slice(44100, SEG - 44100)
        est = {"drums": Y[0], "bass": Y[1], "vocals": Y[3], "guitar": Y[4] + Y[5] + Y[2]}
        log(tag, {k: round(float(sdr(truth[k][:, sl], est[k][:, sl])), 2) for k in truth})
    report("bez pročišćavanja", y)
    N, H = 4096, 1024
    win = np.sqrt(0.5 - 0.5 * np.cos(2 * np.pi * np.arange(N) / N))
    def stft(a):
        pad = np.pad(a, (N, N)); fr = [(pad[i:i + N] * win) for i in range(0, len(pad) - N + 1, H)]
        return np.fft.rfft(np.array(fr), axis=1)
    def istft(S, L):
        out = np.zeros(L + 3 * N); fr = np.fft.irfft(S, axis=1) * win
        for i, f in enumerate(fr): out[i * H:i * H + N] += f
        return out[N:N + L] * (2 * H / N)
    for alpha in (1.0, 1.5, 2.0, 3.0):
        for use_mix in (True,):
            Z = np.zeros_like(y)
            for ch in range(2):
                S = np.stack([stft(y[i, ch]) for i in range(6)])
                P = (np.abs(S) ** 2).sum(0, keepdims=False)  # placeholder
                pw = np.abs(S) ** (2 * alpha) if True else None
                M = pw / (pw.sum(0, keepdims=True) + 1e-20)
                X = stft(x[0, ch]) if use_mix else S.sum(0)
                for i in range(6): Z[i, ch] = istft(M[i] * X, SEG)
            report("Wiener alfa=%.1f" % alpha, Z)
except Exception:
    log(traceback.format_exc())
rep.close()
