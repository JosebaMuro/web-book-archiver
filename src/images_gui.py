"""Ventana «IA para las poses» del escritorio: de dónde saca las imágenes Infinito Avatares.

Orden: motor local (stable-diffusion.cpp integrado o tu servidor local) →
tu servidor FreeLLMAPI → Google AI Studio. Las claves se guardan en
ia-imagenes.json, solo legible por ti.
"""

from __future__ import annotations

import threading
import tkinter as tk
from pathlib import Path
from tkinter import messagebox, ttk

from . import __app_name__
from .images import ImageSettings

PAD = 6


class ImageSettingsWindow:
    def __init__(self, master: tk.Misc, avatars_root: Path) -> None:
        from .sdlocal import MODEL_SIZE, LocalSD

        self.root = avatars_root
        self.engine = LocalSD(avatars_root.parent / "modelos-imagen")
        self.size = MODEL_SIZE
        self.cancel = False
        s = ImageSettings.load(avatars_root)
        self.top = tk.Toplevel(master)
        self.top.title("IA para las poses de los avatares")
        self.top.columnconfigure(1, weight=1)
        self.v = {k: tk.StringVar(value=getattr(s, k)) for k in
                  ("freellmapi_url", "freellmapi_key", "google_key", "local_server_url")}
        self.v_local = tk.BooleanVar(value=s.prefer_local)
        r = 0
        ttk.Label(self.top, text="Infinito Avatares usa esta IA para dibujar las poses (botón IA del editor).",
                  wraplength=460).grid(row=r, column=0, columnspan=3, sticky="w", padx=PAD, pady=PAD)
        r += 1
        lf = ttk.LabelFrame(self.top, text="Local (sin internet)")
        lf.grid(row=r, column=0, columnspan=3, sticky="ew", padx=PAD, pady=PAD)
        lf.columnconfigure(1, weight=1)
        self.v_state = tk.StringVar()
        ttk.Label(lf, textvariable=self.v_state, wraplength=440).grid(row=0, column=0, columnspan=3, sticky="w")
        self.bar = ttk.Progressbar(lf, maximum=1000)
        self.bar.grid(row=1, column=0, columnspan=2, sticky="ew", pady=(PAD, 0))
        self.b_dl = ttk.Button(lf, text="Descargar SD-Turbo (2 GB)", command=self._download)
        self.b_dl.grid(row=1, column=2, padx=(PAD, 0), pady=(PAD, 0))
        ttk.Label(lf, text="Tu servidor local (opcional):").grid(row=2, column=0, sticky="w", pady=(PAD, 0))
        ttk.Entry(lf, textvariable=self.v["local_server_url"]).grid(row=2, column=1, columnspan=2, sticky="ew",
                                                                    pady=(PAD, 0))
        ttk.Label(lf, text="Por ejemplo http://127.0.0.1:1234 (sd-server, LocalAI…). Si lo pones, se usa en vez del "
                  "motor integrado.", wraplength=440, foreground="#666").grid(row=3, column=0, columnspan=3, sticky="w")
        ttk.Checkbutton(lf, text="Probar primero lo local", variable=self.v_local).grid(row=4, column=0, columnspan=3,
                                                                                       sticky="w", pady=(PAD, 0))
        r += 1
        nf = ttk.LabelFrame(self.top, text="En internet")
        nf.grid(row=r, column=0, columnspan=3, sticky="ew", padx=PAD, pady=PAD)
        nf.columnconfigure(1, weight=1)
        for i, (k, label, show) in enumerate((("freellmapi_url", "URL de tu FreeLLMAPI:", ""),
                                              ("freellmapi_key", "Clave de FreeLLMAPI:", "•"),
                                              ("google_key", "Clave de Google AI Studio:", "•"))):
            ttk.Label(nf, text=label).grid(row=i, column=0, sticky="w", pady=2)
            ttk.Entry(nf, textvariable=self.v[k], show=show).grid(row=i, column=1, sticky="ew", pady=2)
        r += 1
        ttk.Button(self.top, text="Guardar", command=self._save).grid(row=r, column=2, sticky="e", padx=PAD, pady=PAD)
        self.top.protocol("WM_DELETE_WINDOW", self._close)
        self._show_state()

    def _show_state(self) -> None:
        if not self.engine.installed:
            self.v_state.set("Este paquete no lleva el motor integrado; puedes usar tu propio servidor local.")
            self.b_dl.state(["disabled"])
        elif self.engine.available():
            self.v_state.set("Motor integrado listo (stable-diffusion.cpp · SD-Turbo). La primera pose tarda más "
                             "mientras carga el modelo.")
            self.b_dl.state(["disabled"])
            self.bar["value"] = 1000
        else:
            self.v_state.set("Motor integrado: falta el modelo SD-Turbo (2 GB, se descarga una vez).")

    def _download(self) -> None:
        self.b_dl.state(["disabled"])
        self.cancel = False

        def prog(done: int, total: int) -> None:
            self.top.after(0, lambda: self.bar.configure(value=1000 * done / max(total, 1)))

        def work() -> None:
            try:
                self.engine.download(prog, lambda: self.cancel)
                msg = None
            except Exception as e:  # noqa: BLE001 - se muestra al usuario
                msg = str(e)
            self.top.after(0, lambda: self._downloaded(msg))

        self.v_state.set("Descargando SD-Turbo…")
        threading.Thread(target=work, daemon=True).start()

    def _downloaded(self, err: str | None) -> None:
        if err and not self.cancel:
            messagebox.showerror(__app_name__, f"No se pudo descargar el modelo: {err}", parent=self.top)
            self.b_dl.state(["!disabled"])
        self._show_state()

    def _save(self) -> None:
        s = ImageSettings(**{k: v.get().strip() for k, v in self.v.items()}, prefer_local=self.v_local.get())
        s.save(self.root)
        self._close()

    def _close(self) -> None:
        self.cancel = True
        self.top.destroy()
