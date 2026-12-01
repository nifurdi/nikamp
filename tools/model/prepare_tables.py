import numpy as np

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

