"""Known ONNX separation models.

Parameters come from UVR's ``model_data_new.json``, matched by UVR's own hash (MD5 of the file's last 10 240 000
bytes); the SHA-256 is checked after every download.

Why Inst HQ 4 is the default (median SDR from python-audio-separator's ``models-scores.json``): its instrumental
scores 15.51 dB, the best of the ONNX-native MDX-Net models, at about a fifth of the compute of the RoFormer models
(16.1-17.2 dB, PyTorch-only checkpoints). htdemucs_ft is no better for instrumentals and needs a 4x heavier
hybrid transformer that does not export to ONNX cleanly.
"""
from __future__ import annotations

from dataclasses import dataclass

UVR_RELEASE = "https://github.com/TRvlvr/model_repo/releases/download/all_public_uvr_models/"


@dataclass(frozen=True)
class MdxModel:
    key: str
    title: str
    filename: str
    sha256: str
    size_bytes: int
    n_fft: int
    dim_f: int
    dim_t_pow: int
    compensate: float
    primary: str  # "Instrumental" or "Vocals"
    hop: int = 1024

    @property
    def url(self) -> str:
        return UVR_RELEASE + self.filename

    @property
    def dim_t(self) -> int:
        return 2 ** self.dim_t_pow

    @property
    def chunk(self) -> int:
        """Samples per model run (the STFT of exactly ``dim_t`` frames)."""
        return self.hop * (self.dim_t - 1)


MODELS: dict[str, MdxModel] = {
    "inst_hq_4": MdxModel(
        key="inst_hq_4",
        title="MDX-Net Inst HQ 4",
        filename="UVR-MDX-NET-Inst_HQ_4.onnx",
        sha256="3c4b5b9b05090fdf238f38ba5046813982d50e2a652e9cb3324ea79720c3c9c8",
        size_bytes=59_074_342,
        n_fft=5120,
        dim_f=2560,
        dim_t_pow=8,
        compensate=1.019,
        primary="Instrumental",
    ),
}

DEFAULT_MODEL = "inst_hq_4"
