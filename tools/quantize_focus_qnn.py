"""Build a QNN HTP candidate from the existing xMusic separator and local WAV mixes."""
from __future__ import annotations

import argparse
import hashlib
from pathlib import Path
import sys
import tempfile
import wave

import numpy as np
import onnx
import onnxruntime as ort
from onnxruntime.quantization import CalibrationDataReader, QuantType, quantize
from onnxruntime.quantization.execution_providers.qnn import get_qnn_qdq_config, qnn_preprocess_model

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT))

from xmusic.separation.stft import MdxStft

RATE = 44_100
NFFT = 5_120
HOP = 1_024
CHUNK = HOP * 255
INPUT_SHAPE = (1, 4, 2560, 256)


def wav_blocks(paths: list[Path], per_file: int):
    for path in paths:
        with wave.open(str(path), "rb") as wav:
            channels = wav.getnchannels()
            if wav.getframerate() != RATE or wav.getsampwidth() != 2 or channels not in (1, 2):
                raise ValueError(f"{path}: expected mono or stereo 44.1 kHz PCM16 WAV")
            end = max(0, wav.getnframes() - CHUNK)
            positions = np.unique(np.linspace(0, end, min(per_file, 1 + end // CHUNK), dtype=np.int64))
            for pos in positions:
                wav.setpos(int(pos))
                pcm = np.frombuffer(wav.readframes(CHUNK), dtype="<i2").reshape(-1, channels).T
                if pcm.shape[1] == 0:
                    continue
                audio = pcm.astype(np.float32) / 32768
                if channels == 1:
                    audio = np.repeat(audio, 2, axis=0)
                yield np.pad(audio, ((0, 0), (0, CHUNK - audio.shape[1])))


class Spectra(CalibrationDataReader):
    def __init__(self, paths: list[Path], per_file: int):
        self.stft = MdxStft(NFFT, HOP, INPUT_SHAPE[2])
        self.paths = paths
        self.per_file = per_file
        self.rewind()

    def rewind(self):
        self.blocks = iter(wav_blocks(self.paths, self.per_file))

    def get_next(self):
        block = next(self.blocks, None)
        if block is None:
            return None
        return {"input": self.stft.forward(block)}


def freeze_batch(source: Path, dest: Path):
    model = onnx.load(source)
    model = onnx.shape_inference.infer_shapes(model)
    for tensor in (*model.graph.input, *model.graph.output, *model.graph.value_info):
        for dim in tensor.type.tensor_type.shape.dim:
            if dim.dim_param == "batch_size":
                dim.dim_value = 1
    assert tuple(d.dim_value for d in model.graph.input[0].type.tensor_type.shape.dim) == INPUT_SHAPE
    onnx.save(model, dest)


def replace_batchnorm(source: Path, dest: Path):
    """Express inference-only BatchNorm as the equivalent channel-wise affine transform."""
    model = onnx.load(source)
    model = onnx.shape_inference.infer_shapes(model)
    tensors = {tensor.name: tensor for tensor in model.graph.initializer}
    rank = {
        tensor.name: len(tensor.type.tensor_type.shape.dim)
        for tensor in (*model.graph.input, *model.graph.value_info)
    }
    nodes = []
    replaced = 0
    for i, node in enumerate(model.graph.node):
        if node.op_type != "BatchNormalization":
            nodes.append(node)
            continue
        attributes = {a.name: onnx.helper.get_attribute_value(a) for a in node.attribute}
        if len(node.input) != 5 or len(node.output) != 1 or attributes.get("training_mode", 0):
            raise ValueError(f"{node.name}: expected inference-only BatchNormalization")
        gamma, beta, mean, variance = (onnx.numpy_helper.to_array(tensors[n]) for n in node.input[1:])
        channels = (1, gamma.size, *((1,) * (rank[node.input[0]] - 2)))
        scale = gamma / np.sqrt(variance + attributes.get("epsilon", 1e-5))
        bias = beta - mean * scale
        prefix = f"xmusic_bn_{i}"
        model.graph.initializer.extend([
            onnx.numpy_helper.from_array(scale.reshape(channels), f"{prefix}_scale"),
            onnx.numpy_helper.from_array(bias.reshape(channels), f"{prefix}_bias"),
        ])
        nodes.extend([
            onnx.helper.make_node("Mul", [node.input[0], f"{prefix}_scale"], [f"{prefix}_scaled"], name=f"{prefix}_mul"),
            onnx.helper.make_node("Add", [f"{prefix}_scaled", f"{prefix}_bias"], [node.output[0]], name=f"{prefix}_add"),
        ])
        replaced += 1
    del model.graph.node[:]
    model.graph.node.extend(nodes)
    used = {name for node in nodes for name in node.input}
    used.update(out.name for out in model.graph.output)
    keep = [tensor for tensor in model.graph.initializer if tensor.name in used]
    del model.graph.initializer[:]
    model.graph.initializer.extend(keep)
    onnx.checker.check_model(model)
    onnx.save(model, dest)
    print(f"Lowered {replaced} BatchNormalization nodes to equivalent Mul/Add", flush=True)


def compare(original: Path, candidate: Path, paths: list[Path], blocks: int):
    opts = ort.SessionOptions()
    opts.intra_op_num_threads = 4
    reference = ort.InferenceSession(str(original), opts, providers=["CPUExecutionProvider"])
    variant = ort.InferenceSession(str(candidate), opts, providers=["CPUExecutionProvider"])
    stft = MdxStft(NFFT, HOP, INPUT_SHAPE[2])
    for block in wav_blocks(paths, blocks):
        inputs = {"input": stft.forward(block)}
        fp = stft.inverse(reference.run(None, inputs)[0], CHUNK)
        qdq = stft.inverse(variant.run(None, inputs)[0], CHUNK)
        # Compare kept audio; the player discards the model's outer FFT margins.
        fp = fp[:, NFFT // 2 : -NFFT // 2].astype(np.float64)
        qdq = qdq[:, NFFT // 2 : -NFFT // 2].astype(np.float64)
        if not np.isfinite(qdq).all():
            raise ValueError("Non-finite samples in QDQ output")
        signal = np.sum(fp * fp)
        error = np.sum((fp - qdq) ** 2)
        print(f"Instrumental waveform SNR vs FP32: {10 * np.log10((signal + 1e-20) / (error + 1e-20)):.1f} dB", flush=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--model", type=Path, default=ROOT / "models" / "UVR-MDX-NET-Inst_HQ_4.onnx")
    parser.add_argument("--calibration", type=Path, nargs="+", required=True, help="Local 44.1 kHz PCM16 WAV mixes")
    parser.add_argument("--reference", type=Path, nargs="+", help="Separate WAV mixes for offline quality comparison")
    parser.add_argument("--blocks-per-file", type=int, default=4)
    parser.add_argument("--lower-batchnorm", action="store_true", help="Replace inference BatchNorm with Mul/Add before quantization")
    parser.add_argument("--output", type=Path, required=True)
    args = parser.parse_args()
    if args.blocks_per_file < 1:
        parser.error("--blocks-per-file must be positive")
    if args.output.resolve() == args.model.resolve():
        parser.error("--output must differ from the input model")

    with tempfile.TemporaryDirectory(prefix="xmusic-qnn-") as work:
        static = Path(work) / "static.onnx"
        preprocessed = Path(work) / "preprocessed.onnx"
        freeze_batch(args.model, static)
        graph = static
        if args.lower_batchnorm:
            graph = Path(work) / "affine.onnx"
            replace_batchnorm(static, graph)
            if args.reference:
                print("Checking equivalence of the FP32 affine graph", flush=True)
                compare(static, graph, args.reference, args.blocks_per_file)
        prepared = preprocessed if qnn_preprocess_model(graph, preprocessed) else graph
        print("Calibrating UInt16 activations / UInt8 weights for QNN HTP", flush=True)
        config = get_qnn_qdq_config(
            prepared, Spectra(args.calibration, args.blocks_per_file),
            activation_type=QuantType.QUInt16, weight_type=QuantType.QUInt8,
            calibration_providers=["CPUExecutionProvider"],
        )
        output = Path(work) / "candidate.onnx"
        quantize(prepared, output, config)
        onnx.checker.check_model(str(output))
        if args.reference:
            compare(static, output, args.reference, args.blocks_per_file)
        data = output.read_bytes()
        args.output.parent.mkdir(parents=True, exist_ok=True)
        args.output.write_bytes(data)
        print(f"{args.output} ({len(data)} bytes), SHA-256 {hashlib.sha256(data).hexdigest()}")


if __name__ == "__main__":
    main()
