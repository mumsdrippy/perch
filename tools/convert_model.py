"""Packs FastestDet.onnx (github.com/dog-qiuqiu/FastestDet, BSD 3-Clause) into person.bin for PersonNet.java.

usage: python3 convert_model.py FastestDet.onnx person.bin
"""
import struct, sys
import numpy as np, onnx
from onnx import numpy_helper as nh

g = onnx.load(sys.argv[1]).graph
init = {t.name: nh.to_array(t) for t in g.initializer}
const = dict(init)
for n in g.node:
    if n.op_type == 'Constant': const[n.output[0]] = nh.to_array(n.attribute[0].t)
attr = lambda n: {a.name: onnx.helper.get_attribute_value(a) for a in n.attribute}
uses, made = {}, {o: n for n in g.node for o in n.output}
for n in g.node:
    for i in n.input: uses.setdefault(i, []).append(n)

slot, ops, blob = {g.input[0].name: 0}, [], []
def new(name):
    slot[name] = len(slot); return slot[name]
def half(a): blob.append(np.asarray(a, dtype='<f2').tobytes())

alias = {}
real = lambda x: alias.get(x, x)
for n in g.node:
    a = attr(n)
    if n.op_type == 'Conv':
        w, b = init[n.input[1]], init[n.input[2]] if len(n.input) > 2 else np.zeros(init[n.input[1]].shape[0])
        nxt = uses.get(n.output[0], [])
        relu = len(nxt) == 1 and nxt[0].op_type == 'Relu'
        out = nxt[0].output[0] if relu else n.output[0]
        assert np.abs(w).max() < 60000
        ops.append((1, slot[real(n.input[0])], new(out), w.shape[1] * a['group'], w.shape[0], w.shape[2], a['strides'][0], a['pads'][0], int(a['group'] > 1), int(relu)))
        half(w); half(b)
    elif n.op_type == 'Relu':
        if n.output[0] not in slot: ops.append((10, slot[real(n.input[0])], new(n.output[0])))
    elif n.op_type == 'MaxPool': ops.append((2, slot[real(n.input[0])], new(n.output[0])))
    elif n.op_type == 'Pad':
        assert list(const[n.input[1]]) == [0, 0, 1, 1, 0, 0, 1, 1]      # belongs to the average pool that follows
        alias[n.output[0]] = real(n.input[0])
    elif n.op_type == 'AveragePool':
        ops.append((3, slot[real(n.input[0])], new(n.output[0])))
    elif n.op_type == 'Resize': ops.append((4, slot[real(n.input[0])], new(n.output[0])))
    elif n.op_type == 'Concat':
        ops.append((5, len(n.input), *[slot[real(i)] for i in n.input], new(n.output[0])))
    elif n.op_type == 'Gather' and n.input[0] in made and made[n.input[0]].op_type == 'Reshape':
        t = made[made[n.input[0]].input[0]]                      # Reshape, Transpose, Reshape, Gather: every second channel
        assert t.op_type == 'Transpose'
        ops.append((6, slot[real(made[t.input[0]].input[0])], new(n.output[0]), int(const[n.input[1]])))
    elif n.op_type == 'Add': ops.append((7, slot[real(n.input[0])], slot[real(n.input[1])], new(n.output[0])))
    elif n.op_type == 'Sigmoid': ops.append((8, slot[real(n.input[0])], new(n.output[0])))
    elif n.op_type == 'Transpose' and a['perm'] == [0, 3, 2, 1]: alias[n.output[0]] = real(n.input[0])
    elif n.op_type == 'Softmax': ops.append((9, slot[real(n.input[0])], new(n.output[0])))
    elif n.op_type in ('Reshape', 'Transpose', 'Gather', 'Constant', 'Shape', 'Slice'): pass
    else: raise SystemExit('unknown ' + n.op_type)
last = real(g.output[0].name)
with open(sys.argv[2], 'wb') as f:
    f.write(b'PNT1' + struct.pack('>HHH', len(ops), len(slot), slot[last]))
    for o in ops: f.write(struct.pack('>B' + 'h' * (len(o) - 1), *o))
    f.write(b''.join(blob))
print(len(ops), 'steps,', len(slot), 'slots')
