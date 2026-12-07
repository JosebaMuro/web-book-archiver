#!/usr/bin/env python3
"""Crea un modelo GGUF diminuto (arquitectura qwen2, pesos aleatorios) para probar
el puente JNI sin descargar un modelo real. Reutiliza el vocabulario de Qwen2 que
trae llama.cpp en models/ggml-vocab-qwen2.gguf. El texto que genera no tiene
sentido: solo sirve para comprobar carga, plantilla de chat, tokenización y
generación de principio a fin.

Uso: make_tiny_model.py <llama.cpp> <salida.gguf>
"""
import sys
from pathlib import Path

import numpy as np

llama_dir, out = Path(sys.argv[1]), sys.argv[2]
sys.path.insert(0, str(llama_dir / "gguf-py"))
import gguf  # noqa: E402

vocab = gguf.GGUFReader(str(llama_dir / "models" / "ggml-vocab-qwen2.gguf"))

n_embd, n_layer, n_head, n_head_kv, n_ff, n_ctx = 64, 2, 4, 2, 128, 2048
head_dim = n_embd // n_head
rng = np.random.default_rng(1234)

w = gguf.GGUFWriter(out, "qwen2")
w.add_name("tiny-test")
w.add_context_length(n_ctx)
w.add_embedding_length(n_embd)
w.add_block_count(n_layer)
w.add_feed_forward_length(n_ff)
w.add_head_count(n_head)
w.add_head_count_kv(n_head_kv)
w.add_layer_norm_rms_eps(1e-6)
w.add_rope_freq_base(1000000.0)
w.add_file_type(gguf.LlamaFileType.ALL_F32)

# Copia todos los metadatos tokenizer.* del vocabulario de Qwen2.
n_vocab = None
for field in vocab.fields.values():
    if not field.name.startswith("tokenizer."):
        continue
    vtype = field.types[0]
    if vtype == gguf.GGUFValueType.ARRAY:
        sub = field.types[-1]
        if sub == gguf.GGUFValueType.STRING:
            val = [bytes(field.parts[i]).decode("utf-8", "replace") for i in field.data]
        else:
            val = [field.parts[i].tolist()[0] for i in field.data]
        if field.name == "tokenizer.ggml.tokens":
            n_vocab = len(val)
        w.add_key_value(field.name, val, vtype, sub_type=sub)
    elif vtype == gguf.GGUFValueType.STRING:
        w.add_key_value(field.name, bytes(field.parts[-1]).decode("utf-8"), vtype)
    else:
        w.add_key_value(field.name, field.parts[-1].tolist()[0], vtype)
if "tokenizer.chat_template" not in vocab.fields:
    w.add_chat_template(
        "{% for message in messages %}{{'<|im_start|>' + message['role'] + '\\n' + message['content'] + '<|im_end|>' + '\\n'}}"
        "{% endfor %}{% if add_generation_prompt %}{{ '<|im_start|>assistant\\n' }}{% endif %}")


def t(name, *shape):
    w.add_tensor(name, (rng.standard_normal(shape) * 0.05).astype(np.float32))


t("token_embd.weight", n_vocab, n_embd)
w.add_tensor("output_norm.weight", np.ones(n_embd, dtype=np.float32))
t("output.weight", n_vocab, n_embd)
for i in range(n_layer):
    p = f"blk.{i}."
    w.add_tensor(p + "attn_norm.weight", np.ones(n_embd, dtype=np.float32))
    t(p + "attn_q.weight", n_embd, n_embd)
    t(p + "attn_k.weight", n_head_kv * head_dim, n_embd)
    t(p + "attn_v.weight", n_head_kv * head_dim, n_embd)
    w.add_tensor(p + "attn_q.bias", np.zeros(n_embd, dtype=np.float32))
    w.add_tensor(p + "attn_k.bias", np.zeros(n_head_kv * head_dim, dtype=np.float32))
    w.add_tensor(p + "attn_v.bias", np.zeros(n_head_kv * head_dim, dtype=np.float32))
    t(p + "attn_output.weight", n_embd, n_embd)
    w.add_tensor(p + "ffn_norm.weight", np.ones(n_embd, dtype=np.float32))
    t(p + "ffn_gate.weight", n_ff, n_embd)
    t(p + "ffn_up.weight", n_ff, n_embd)
    t(p + "ffn_down.weight", n_embd, n_ff)

w.write_header_to_file()
w.write_kv_data_to_file()
w.write_tensors_to_file()
w.close()
print(f"{out}: vocab={n_vocab}")
