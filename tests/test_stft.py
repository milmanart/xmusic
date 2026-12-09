import numpy as np

from xmusic.separation.stft import MdxStft


def test_roundtrip_is_exact_when_no_bins_are_cut():
    rng = np.random.default_rng(1)
    st = MdxStft(n_fft=5120, hop=1024, dim_f=5120 // 2 + 1)
    length = 1024 * 255
    x = rng.standard_normal((2, length)).astype(np.float32) * 0.3
    spec = st.forward(x)
    assert spec.shape == (1, 4, 2561, 256)
    y = st.inverse(spec, length)
    assert y.shape == x.shape
    assert np.max(np.abs(y - x)) < 1e-4


def test_model_layout_and_cut_bin_only_loses_the_top_bin():
    rng = np.random.default_rng(2)
    st = MdxStft(n_fft=5120, hop=1024, dim_f=2560)
    length = 1024 * 255
    # Band-limited noise (no energy in the very top bin): the cut must be inaudible.
    x = rng.standard_normal((2, length)).astype(np.float32)
    spectrum = np.fft.rfft(x, axis=-1)
    spectrum[:, int(spectrum.shape[-1] * 0.9) :] = 0
    x = np.fft.irfft(spectrum, n=length, axis=-1).astype(np.float32)
    spec = st.forward(x)
    assert spec.shape == (1, 4, 2560, 256)
    # Channel order: L.re, L.im, R.re, R.im
    left_only = x.copy()
    left_only[1] = 0
    s2 = st.forward(left_only)
    assert np.allclose(s2[0, 2:], 0, atol=1e-6)
    assert not np.allclose(s2[0, :2], 0)
    y = st.inverse(spec, length)
    err = np.sqrt(np.mean((y - x) ** 2)) / np.sqrt(np.mean(x**2))
    assert err < 1e-4


def test_matches_reference_dft_for_one_frame():
    rng = np.random.default_rng(3)
    n_fft, hop = 512, 128
    st = MdxStft(n_fft=n_fft, hop=hop, dim_f=n_fft // 2 + 1)
    length = hop * 15
    x = rng.standard_normal((2, length)).astype(np.float32)
    spec = st.forward(x)
    padded = np.pad(x[0], (n_fft // 2, n_fft // 2), mode="reflect")
    frame = padded[3 * hop : 3 * hop + n_fft] * st.window
    ref = np.fft.rfft(frame)
    assert np.allclose(spec[0, 0, :, 3], ref.real, atol=1e-3)
    assert np.allclose(spec[0, 1, :, 3], ref.imag, atol=1e-3)
