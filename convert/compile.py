"""ONNX를 NPU용 컨텍스트로 컴파일한다. compile.py <나올 폴더> <첫 onnx> [<가중치를 나눠 쓸 onnx> ...]

기본값은 Galaxy S26 Ultra의 Snapdragon 8 Elite Gen 5(SM8850, HTP v81). 폰은 필요 없다.
onnxruntime-qnn의 QNN 판은 앱에 넣는 qnn-runtime(2.53)과 같아야 한다.
"""
import argparse, os, time
import onnxruntime as ort, onnxruntime_qnn as qnn


def options(soc, arch, extra=None):
    return {"backend_path": qnn.get_qnn_htp_path(), "soc_model": soc, "htp_arch": arch, "enable_htp_fp16_precision": "1",
            "enable_htp_spill_fill_buffer": "1", "htp_graph_finalization_optimization_mode": "3", **(extra or {})}


def device():
    ort.register_execution_provider_library("QNNExecutionProvider", qnn.get_library_path())
    return [d for d in ort.get_ep_devices() if d.ep_name == "QNNExecutionProvider"][:1]


if __name__ == "__main__":
    a = argparse.ArgumentParser()
    a.add_argument("out"); a.add_argument("src", nargs="+")
    a.add_argument("--soc", default="87"); a.add_argument("--arch", default="81"); a.add_argument("--opt", default="3")
    a = a.parse_args()
    dev, keep = device(), []
    os.makedirs(a.out, exist_ok=True)
    for i, src in enumerate(a.src):
        t = time.time()
        so = ort.SessionOptions()
        cfg = {"session.disable_cpu_ep_fallback": "1", "ep.context_enable": "1", "ep.context_embed_mode": "0",
               "ep.context_file_path": os.path.join(a.out, os.path.basename(src))}
        if len(a.src) > 1:
            cfg["ep.share_ep_contexts"] = "1"
            if i == len(a.src) - 1:
                cfg["ep.stop_share_ep_contexts"] = "1"
        for k, v in cfg.items():
            so.add_session_config_entry(k, v)
        so.add_provider_for_devices(dev, options(a.soc, a.arch, {"htp_graph_finalization_optimization_mode": a.opt}))
        keep.append(ort.InferenceSession(src, so))
        print(f"{src}: {time.time() - t:.0f}s", flush=True)
