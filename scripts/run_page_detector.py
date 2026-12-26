# Runs one of the app's page detectors on inputs the app's own code made, so a recording of a page's lines and bubbles
# is what the phone's models answer. Called by PageReplayRecorder (docs/dev/testing.md, "Replaying page readings").
# usage: run_page_detector.py <model.onnx> <folder>
#   reads <folder>/<input name>.<dtype>.<AxBxC>.in, writes <folder>/<n>.<dtype>.<AxBxC>.out, raw little-endian values
import pathlib
import sys

import numpy as np
import onnxruntime

model, folder = sys.argv[1], pathlib.Path(sys.argv[2])
feed = {}
for file in folder.glob("*.in"):
    name, dtype, shape, _ = file.name.split(".")
    feed[name] = np.fromfile(file, dtype).reshape([int(n) for n in shape.split("x")])
session = onnxruntime.InferenceSession(model, providers=["CPUExecutionProvider"])
for n, answer in enumerate(session.run(None, feed)):
    shape = "x".join(str(side) for side in answer.shape)
    answer.tofile(folder / f"{n}.{answer.dtype}.{shape}.out")
