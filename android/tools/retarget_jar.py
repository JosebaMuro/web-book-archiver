#!/usr/bin/env python3
"""Baja la versión de formato de las clases de un .jar (p. ej. 69 = Java 25 → 61 = Java 17).

LiteRT-LM se publica compilado con Kotlin para Java 25 y el R8 de las build-tools
35 solo lee hasta Java 21. El código de Kotlin no usa nada propio de Java 18+
(R8 desazucara igualmente invokedynamic y StringConcatFactory), así que basta con
cambiar el número de versión de la cabecera de cada .class.
Uso: retarget_jar.py entrada.jar salida.jar [versión=61]
"""
import sys, zipfile

src, dst = sys.argv[1], sys.argv[2]
target = int(sys.argv[3]) if len(sys.argv) > 3 else 61
changed = 0
with zipfile.ZipFile(src) as zin, zipfile.ZipFile(dst, "w", zipfile.ZIP_DEFLATED) as zout:
    for info in zin.infolist():
        data = zin.read(info.filename)
        if info.filename.endswith(".class") and data[:4] == b"\xca\xfe\xba\xbe":
            major = int.from_bytes(data[6:8], "big")
            if major > target:
                data = data[:6] + target.to_bytes(2, "big") + data[8:]
                changed += 1
        zout.writestr(info, data)
print(f"    {src.split('/')[-1]}: {changed} clases a la versión {target}")
