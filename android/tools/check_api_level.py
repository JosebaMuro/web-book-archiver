#!/usr/bin/env python3
"""Comprueba que el dex no usa APIs de Android/Java más nuevas que minSdk.

Sustituye a la comprobación "NewApi" de Android Lint (que necesita el plugin de
Android). Lee api-versions.xml del SDK y las referencias de `dexdump -d`.
Uso: check_api_level.py <SDK> <compileSdk> <minSdk> <dexdump> <classes.dex>...
Imprime las referencias por encima de minSdk; el script de compilación las
compara con una lista de usos ya revisados (protegidos con SDK_INT).
"""
import re
import subprocess
import sys
import xml.etree.ElementTree as ET

sdk, compile_sdk, min_sdk, dexdump = sys.argv[1], sys.argv[2], int(sys.argv[3]), sys.argv[4]
dexes = sys.argv[5:]

tree = ET.parse(f"{sdk}/platforms/android-{compile_sdk}/data/api-versions.xml")
classes = {}
for c in tree.getroot().iter("class"):
    name = c.get("name")
    since = int(c.get("since", "1"))
    methods = {}
    for m in c.iter("method"):
        methods[m.get("name")] = int(m.get("since", since))
    fields = {f.get("name"): int(f.get("since", since)) for f in c.iter("field")}
    supers = [e.get("name") for e in c.iter("extends")] + [i.get("name") for i in c.iter("implements")]
    classes[name] = (since, methods, fields, supers)


def lookup(cls, member, kind, seen=None):
    seen = seen or set()
    if cls in seen or cls not in classes:
        return None
    seen.add(cls)
    since, methods, fields, supers = classes[cls]
    table = methods if kind == "m" else fields
    if member in table:
        return table[member]
    for s in supers:
        r = lookup(s, member, kind, seen)
        if r is not None:
            return r
    return None


REF = re.compile(r"(invoke-\S+|[is]get\S*|[is]put\S*|new-instance|const-class|check-cast|instance-of) .*?, (L[^;]+;)(?:\.([^:]+):(\S+))?")
found = {}
for dex in dexes:
    out = subprocess.run([dexdump, "-d", dex], capture_output=True, text=True, errors="replace").stdout
    current = None
    for line in out.splitlines():
        m = re.search(r"Class descriptor\s+: '(L[^']+;)'", line)
        if m:
            current = m.group(1)[1:-1]
            continue
        m = REF.search(line)
        if not m:
            continue
        cls = m.group(2)[1:-1]
        member, sig = m.group(3), m.group(4)
        if not (cls.startswith("android/") or cls.startswith("java/") or cls.startswith("javax/")):
            continue
        if member is None:
            level = classes.get(cls, (1,))[0]
            key = f"{cls}"
        elif m.group(1).startswith("invoke"):
            level = lookup(cls, f"{member}{sig}", "m")
            key = f"{cls}.{member}{sig}"
        else:
            level = lookup(cls, member, "f")
            key = f"{cls}.{member}"
        if level is None:
            level = classes.get(cls, (1,))[0]
        if level > min_sdk:
            found.setdefault(key, (level, set()))[1].add(current)

for key, (level, users) in sorted(found.items(), key=lambda kv: -kv[1][0]):
    print(f"API {level}: {key}  <- {', '.join(sorted(u.split('/')[-1] for u in users))}")
