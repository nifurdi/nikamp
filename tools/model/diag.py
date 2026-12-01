import numpy as np, onnx
from onnx import numpy_helper
from huggingface_hub import hf_hub_download
m = onnx.load(hf_hub_download("StemSplitio/htdemucs-onnx", "htdemucs.onnx"))
T = {}
for nd in m.graph.node:
    if nd.op_type == "Constant" and nd.output[0] in ("/real_stft/Constant_14_output_0", "/real_stft/Constant_15_output_0", "/real_istft/Constant_7_output_0", "/real_istft/Constant_8_output_0"):
        T[nd.output[0]] = numpy_helper.to_array(nd.attribute[0].t)[:, 0, :].astype(np.float64)
# usage of the kernels
for nd in m.graph.node:
    if any(i in T for i in nd.input):
        print("USED BY", nd.op_type, nd.name, list(nd.input), [(a.name, onnx.helper.get_attribute_value(a)) for a in nd.attribute])
N = 4096; n = np.arange(N)
hann = 0.5 - 0.5 * np.cos(2 * np.pi * n / N)
for name, W in T.items():
    print("==", name, W.shape, "row0[:4]", W[0, :4], "row0 max", np.abs(W[0]).max(), "row1 max", np.abs(W[1]).max(), "row2048 max", np.abs(W[2048]).max())
    for wname, w in (("hann", hann), ("ones", np.ones(N)), ("sqrt_hann", np.sqrt(hann))):
        errs = []
        for r in [0, 1, 2, 5, 100, 1000, 2047, 2048]:
            C = w * np.cos(2 * np.pi * ((r * n) % N) / N); S = w * np.sin(2 * np.pi * ((r * n) % N) / N)
            A = np.stack([C, S], 1); coef, *_ = np.linalg.lstsq(A, W[r], rcond=None)
            e = np.abs(A @ coef - W[r]).max() / (np.abs(W[r]).max() + 1e-12)
            errs.append("r%d:a=%.3g b=%.3g e=%.1e" % (r, coef[0], coef[1], e))
        print("  ", wname, " | ".join(errs))
