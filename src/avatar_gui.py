"""Ventana «Avatar lector» del escritorio (Tkinter).

El avatar elegido lee en voz alta un libro EPUB (los que genera la app u otros),
frase a frase, con la boca y la expresión sincronizadas. Los avatares se crean
desde cualquier imagen (colocando ojos y boca con tres clics, o como objeto con
cara de dibujo animado) y se importan y exportan como .wbavatar, el mismo
archivo que usa la app Android (allí la IA localiza la cara sola).
"""

from __future__ import annotations

import tkinter as tk
from dataclasses import replace
from pathlib import Path
from tkinter import filedialog, messagebox, simpledialog, ttk

from PIL import Image, ImageTk

from . import __app_name__
from .avatar import EXTENSION, INFINITO, AvatarSpec, AvatarStore, epub_chapters, expression_of, manual, object_avatar, sentences, slug
from . import muse
from .avatar_render import AvatarRenderer, MuseRenderer
from .tts import Speaker, create_speaker, now_ms

PAD = 6
VIEW = (360, 480)


def editor(store: AvatarStore) -> muse.Editor:
    return muse.shared_editor(store.root)


class AvatarWindow:
    def __init__(self, master: tk.Misc, store: AvatarStore | None = None, speaker: Speaker | None = None,
                 book: Path | None = None) -> None:
        self.store = store or AvatarStore()
        self.speaker = speaker or create_speaker()
        self.top = tk.Toplevel(master)
        self.top.title("Avatar lector")
        self.top.minsize(760, 560)
        self.top.protocol("WM_DELETE_WINDOW", self.close)
        self.entries = []
        self.spec = AvatarSpec()
        self.folder = self.store.root
        self.renderer: AvatarRenderer | MuseRenderer | None = None
        self._sig = self.store.signature()
        self._sig_at = 0.0
        self.placing: list[tuple[float, float]] | None = None
        self.chapters: list[tuple[str, str]] = []
        self.queue_sentences: list[str] = []
        self.reading = False
        self.fullscreen = False
        self._photo = None
        self._closed = False
        self.view = VIEW

        self.v_avatar = tk.StringVar()
        self.v_name = tk.StringVar()
        self.v_voice = tk.StringVar()
        self.v_rate = tk.DoubleVar(value=1.0)
        self.v_pitch = tk.DoubleVar(value=1.0)
        self.v_chapter = tk.StringVar()
        self.v_caption = tk.StringVar()
        self.v_info = tk.StringVar()
        self.v_book = tk.StringVar(value="Ningún libro abierto.")

        self._build()
        self._refresh_list()
        self._voices = self.speaker.voices()
        self.w_voice.configure(values=["Predeterminada"] + [d for _, d in self._voices])
        self._show_voice()
        if not self.speaker.has_audio:
            self.v_info.set(self.v_info.get() + "\nNo hay voz instalada: en Linux instala «espeak-ng» "
                            "(sudo apt install espeak-ng). Mientras, el avatar lee con subtítulos.")
        if book is not None:
            self._load_book(book)
        self.top.after(40, self._tick)

    # ------------------------------------------------------------------ interfaz
    def _build(self) -> None:
        left = ttk.Frame(self.top, padding=PAD)
        left.pack(side="left", fill="both")
        self.canvas = tk.Label(left, background="#181a20", cursor="arrow")
        self.canvas.pack()
        self.canvas.bind("<Button-1>", self._click)
        self.caption = ttk.Label(left, textvariable=self.v_caption, wraplength=VIEW[0], justify="center")
        self.caption.pack(fill="x", pady=PAD)

        right = ttk.Frame(self.top, padding=PAD)
        right.pack(side="left", fill="both", expand=True)

        av = ttk.LabelFrame(right, text="Avatar", padding=PAD)
        av.pack(fill="x")
        self.w_avatar = ttk.Combobox(av, textvariable=self.v_avatar, state="readonly")
        self.w_avatar.grid(row=0, column=0, columnspan=3, sticky="ew")
        self.w_avatar.bind("<<ComboboxSelected>>", lambda _e: self._select())
        ttk.Button(av, text="Nuevo desde imagen…", command=self._new_from_image).grid(row=1, column=0, sticky="ew", pady=(PAD, 0))
        ttk.Button(av, text="Importar…", command=self._import).grid(row=1, column=1, sticky="ew", padx=PAD, pady=(PAD, 0))
        ttk.Button(av, text="Exportar…", command=self._export).grid(row=1, column=2, sticky="ew", pady=(PAD, 0))
        ttk.Button(av, text="Colocar ojos y boca", command=self._start_placing).grid(row=2, column=0, sticky="ew", pady=(PAD, 0))
        ttk.Button(av, text="Es un objeto", command=self._as_object).grid(row=2, column=1, sticky="ew", padx=PAD, pady=(PAD, 0))
        ttk.Button(av, text="Borrar", command=self._delete).grid(row=2, column=2, sticky="ew", pady=(PAD, 0))
        ttk.Button(av, text="Crear y editar avatares animados (Infinito Avatares)…",
                   command=self._open_editor).grid(row=5, column=0, columnspan=3, sticky="ew", pady=(PAD, 0))
        ttk.Button(av, text="IA para las poses (local, FreeLLMAPI, Google)…",
                   command=self._image_ai).grid(row=6, column=0, columnspan=3, sticky="ew", pady=(PAD, 0))
        ttk.Label(av, text="Nombre:").grid(row=3, column=0, sticky="w", pady=(PAD, 0))
        e = ttk.Entry(av, textvariable=self.v_name)
        e.grid(row=3, column=1, columnspan=2, sticky="ew", pady=(PAD, 0))
        e.bind("<FocusOut>", lambda _e: self._save_name())
        e.bind("<Return>", lambda _e: self._save_name())
        ttk.Label(av, textvariable=self.v_info, wraplength=360, foreground="#555").grid(row=4, column=0, columnspan=3, sticky="w", pady=(PAD, 0))
        av.columnconfigure((0, 1, 2), weight=1)

        vz = ttk.LabelFrame(right, text=f"Voz · {self.speaker.name}", padding=PAD)
        vz.pack(fill="x", pady=(PAD, 0))
        self.w_voice = ttk.Combobox(vz, textvariable=self.v_voice, state="readonly")
        self.w_voice.grid(row=0, column=0, columnspan=2, sticky="ew")
        self.w_voice.bind("<<ComboboxSelected>>", lambda _e: self._voice_changed())
        ttk.Label(vz, text="Velocidad").grid(row=1, column=0, sticky="w")
        ttk.Scale(vz, from_=0.5, to=2.0, variable=self.v_rate, command=lambda _v: self._voice_changed()).grid(row=1, column=1, sticky="ew")
        ttk.Label(vz, text="Tono").grid(row=2, column=0, sticky="w")
        ttk.Scale(vz, from_=0.5, to=1.8, variable=self.v_pitch, command=lambda _v: self._voice_changed()).grid(row=2, column=1, sticky="ew")
        ttk.Button(vz, text="Probar voz", command=self._try_voice).grid(row=3, column=0, columnspan=2, sticky="w", pady=(PAD, 0))
        vz.columnconfigure(1, weight=1)

        bk = ttk.LabelFrame(right, text="Leer en voz alta", padding=PAD)
        bk.pack(fill="both", expand=True, pady=(PAD, 0))
        ttk.Button(bk, text="Abrir libro (EPUB)…", command=self._open_book).grid(row=0, column=0, sticky="w")
        ttk.Label(bk, textvariable=self.v_book, wraplength=300).grid(row=0, column=1, columnspan=2, sticky="w", padx=PAD)
        self.w_chapter = ttk.Combobox(bk, textvariable=self.v_chapter, state="readonly")
        self.w_chapter.grid(row=1, column=0, columnspan=3, sticky="ew", pady=(PAD, 0))
        ttk.Button(bk, text="Leer", command=self._read).grid(row=2, column=0, sticky="ew", pady=(PAD, 0))
        ttk.Button(bk, text="Detener", command=self._stop).grid(row=2, column=1, sticky="ew", padx=PAD, pady=(PAD, 0))
        ttk.Button(bk, text="Pantalla completa", command=self._toggle_full).grid(row=2, column=2, sticky="ew", pady=(PAD, 0))
        self.text = tk.Text(bk, height=6, wrap="word")
        self.text.grid(row=3, column=0, columnspan=3, sticky="nsew", pady=(PAD, 0))
        self.text.insert("1.0", "También puedes escribir o pegar aquí un texto y pulsar «Leer».")
        bk.columnconfigure((0, 1, 2), weight=1)
        bk.rowconfigure(3, weight=1)

    # ------------------------------------------------------------------ colección
    def _refresh_list(self) -> None:
        self.entries = self.store.list()
        active = self.store.active()
        names = ["Libro (personaje integrado)"] + [e.spec.name for e in self.entries]
        self.w_avatar.configure(values=names)
        idx = 0
        if active:
            idx = next((i + 1 for i, e in enumerate(self.entries) if e.id == active.id), 0)
        self.w_avatar.current(idx)
        self._use(active.spec if active else AvatarSpec(), active.folder if active else self.store.root)

    def _select(self) -> None:
        i = self.w_avatar.current()
        entry = self.entries[i - 1] if i > 0 else None
        self.store.set_active(entry.id if entry else None)
        self._use(entry.spec if entry else AvatarSpec(), entry.folder if entry else self.store.root)

    def _use(self, spec: AvatarSpec, folder: Path) -> None:
        self.spec, self.folder = spec, folder
        self.placing = None
        self.renderer = (MuseRenderer if spec.muse else AvatarRenderer)(spec, folder, self.view)
        self.v_name.set(spec.name)
        self.v_rate.set(spec.rate)
        self.v_pitch.set(spec.pitch)
        self._show_voice()
        self.speaker.configure(spec.voice, spec.rate, spec.pitch)
        if spec.muse is not None:
            n = len({s for s in muse.STATES if spec.muse.clip(s)} | {c.id for c in spec.muse.custom if c.clip})
            info = (f"Avatar animado de Infinito Avatares ({n} estados animados). Se cambia y rehace en "
                    "«Crear y editar avatares animados».")
            r = self.renderer
            if isinstance(r, MuseRenderer) and any(Path(f).suffix.lower() in (".mp4", ".webm", ".mov", ".m4v")
                                                   for f in spec.muse.states.values()):
                from .avatar_render import ffmpeg_path
                if ffmpeg_path() is None:
                    info += " Sus clips son MP4 y este equipo no tiene ffmpeg: rehazlos en formato GIF para verlos animados."
        elif spec.builtin:
            info = "Personaje integrado. Crea el tuyo con «Nuevo desde imagen…» o importa un .wbavatar."
        elif spec.kind == "FACE":
            info = "Cara" + (f": {spec.description}." if spec.description else ".") + \
                " Si la boca o los ojos no están en su sitio, pulsa «Colocar ojos y boca»."
        else:
            info = "Objeto sin cara: lleva ojos y boca de dibujo animado."
        self.v_info.set(info)

    def _show_voice(self) -> None:
        if not hasattr(self, "_voices"):
            return
        names = [v for v, _ in self._voices]
        self.w_voice.current(names.index(self.spec.voice) + 1 if self.spec.voice in names else 0)

    def _save(self, spec: AvatarSpec) -> None:
        if self.spec.builtin and self.folder == self.store.root:
            folder = self.store.new_dir(spec.name)
            self.store.save(folder, spec)
            self.store.set_active(folder.name)
            self._refresh_list()
            return
        self.store.save(self.folder, spec)
        self.spec = spec

    def _save_name(self) -> None:
        name = self.v_name.get().strip()
        if self.spec.muse is not None:
            self.v_name.set(self.spec.name)  # el nombre se cambia en Infinito Avatares
            return
        if name and name != self.spec.name and not (self.spec.builtin and self.folder == self.store.root):
            self._save(replace(self.spec, name=name))
            cur = self.w_avatar.current()
            self.entries = self.store.list()
            self.w_avatar.configure(values=["Libro (personaje integrado)"] + [e.spec.name for e in self.entries])
            self.w_avatar.current(cur)

    def _voice_changed(self) -> None:
        i = self.w_voice.current()
        voice = self._voices[i - 1][0] if i > 0 else None
        rate, pitch = round(float(self.v_rate.get()), 2), round(float(self.v_pitch.get()), 2)
        self.speaker.configure(voice, rate, pitch)
        if (voice, rate, pitch) != (self.spec.voice, self.spec.rate, self.spec.pitch):
            spec = replace(self.spec, voice=voice, rate=rate, pitch=pitch)
            if self.spec.builtin and self.folder == self.store.root:
                self.spec = spec  # el integrado no se guarda hasta crear uno propio
            else:
                self._save(spec)

    def _new_from_image(self) -> None:
        path = filedialog.askopenfilename(parent=self.top, title="Imagen del avatar", filetypes=[
            ("Imágenes", "*.png *.jpg *.jpeg *.webp *.gif *.bmp"), ("Todos", "*.*")])
        if not path:
            return
        try:
            img = Image.open(path)
            img.load()
        except OSError:
            messagebox.showerror(__app_name__, "No es una imagen válida.", parent=self.top)
            return
        name = simpledialog.askstring(__app_name__, "Nombre del avatar:", parent=self.top,
                                      initialvalue=Path(path).stem[:30]) or Path(path).stem[:30] or "Avatar"
        img.thumbnail((1024, 1024))
        alpha = img.mode in ("RGBA", "LA", "P")
        folder = self.store.new_dir(name)
        fname = "imagen.png" if alpha else "imagen.jpg"
        (img.convert("RGBA") if alpha else img.convert("RGB")).save(folder / fname, quality=92)
        spec = object_avatar(AvatarSpec(name=name, image=fname, voice=self.spec.voice,
                                        rate=self.spec.rate, pitch=self.spec.pitch))
        self.store.save(folder, spec)
        self.store.set_active(folder.name)
        self._refresh_list()
        if messagebox.askyesno(__app_name__, "¿La imagen tiene cara (persona, dibujo o animal)?\n\n"
                               "Sí: haz clic en un ojo, en el otro y en la boca.\n"
                               "No: se le pondrán ojos y boca de dibujo animado.", parent=self.top):
            self._start_placing()

    def _open_editor(self) -> None:
        ed = editor(self.store)
        if ed.exe is None:
            messagebox.showerror(__app_name__, "Este paquete no lleva Infinito Avatares.", parent=self.top)
            return
        try:
            url = muse.open_editor(ed)
        except (OSError, RuntimeError, TimeoutError) as e:
            messagebox.showerror(__app_name__, f"No se pudo abrir Infinito Avatares: {e}", parent=self.top)
            return
        self.v_caption.set("Infinito Avatares está abierto en el navegador. Los avatares que crees "
                           "aparecerán aquí solos.\n" + url.split("#")[0])

    def _image_ai(self) -> None:
        from .images_gui import ImageSettingsWindow

        ImageSettingsWindow(self.top, self.store.root)

    def _start_placing(self) -> None:
        if self.spec.builtin or self.spec.muse is not None:
            return
        self.placing = []
        self.renderer = AvatarRenderer(replace(self.spec, kind="OBJECT"), self.folder, self.view)
        self.v_caption.set("Haz clic en la imagen: 1) un ojo, 2) el otro ojo, 3) el centro de la boca.")

    def _click(self, event) -> None:
        if self.placing is None or self.renderer is None:
            return
        x0, y0, x1, y1 = self.renderer.dst
        if not (x0 <= event.x <= x1 and y0 <= event.y <= y1):
            return
        self.placing.append(((event.x - x0) / (x1 - x0), (event.y - y0) / (y1 - y0)))
        if len(self.placing) == 3:
            spec = manual(self.spec, *self.placing)
            self._save(spec)
            self._use(spec, self.folder)
            self.v_caption.set("Listo. ¡Hola!")

    def _as_object(self) -> None:
        if self.spec.builtin or self.spec.muse is not None:
            return
        spec = object_avatar(self.spec, None, self.spec.description)
        self._save(spec)
        self._use(spec, self.folder)

    def _delete(self) -> None:
        if self.spec.builtin or self.folder == self.store.root:
            return
        if messagebox.askyesno(__app_name__, f"¿Borrar «{self.spec.name}»?", parent=self.top):
            ident = (INFINITO if self.folder.parent == self.store.infinito_root else "") + self.folder.name
            self.store.delete(ident)
            self.store.set_active(None)
            self._refresh_list()

    def _import(self) -> None:
        path = filedialog.askopenfilename(parent=self.top, title="Importar avatar",
                                          filetypes=[("Avatar", f"*.{EXTENSION} *.zip"), ("Todos", "*.*")])
        if not path:
            return
        try:
            entry = self.store.import_(Path(path))
        except (ValueError, OSError, KeyError) as e:
            messagebox.showerror(__app_name__, f"No se pudo importar: {e}", parent=self.top)
            return
        self.store.set_active(entry.id)
        self._refresh_list()

    def _export(self) -> None:
        if self.spec.builtin or self.folder == self.store.root:
            messagebox.showinfo(__app_name__, "El personaje integrado no se exporta: crea o elige un avatar.", parent=self.top)
            return
        self._save_name()
        ext = "zip" if self.spec.muse is not None else EXTENSION
        path = filedialog.asksaveasfilename(parent=self.top, title="Exportar avatar", defaultextension=f".{ext}",
                                            initialfile=f"{slug(self.spec.name)}.{ext}",
                                            filetypes=[("Avatar", f"*.{ext}")])
        if path:
            self.store.export(self.folder, path)

    # ------------------------------------------------------------------ lectura
    def _try_voice(self) -> None:
        self._stop()
        self._say_all([f"¡Hola! Soy {self.v_name.get().strip() or self.spec.name}. ¿Qué libro leemos hoy?"])

    def _open_book(self) -> None:
        path = filedialog.askopenfilename(parent=self.top, title="Libro EPUB", filetypes=[("EPUB", "*.epub")])
        if path:
            self._load_book(Path(path))

    def _load_book(self, path: Path) -> None:
        try:
            self.chapters = epub_chapters(path)
        except Exception as e:  # noqa: BLE001 - EPUB dañado o de otro programa
            messagebox.showerror(__app_name__, f"No se pudo leer el libro: {e}", parent=self.top)
            return
        self.v_book.set(f"{path.name} · {len(self.chapters)} capítulos")
        self.w_chapter.configure(values=[f"{i + 1}. {t}" for i, (t, _) in enumerate(self.chapters)])
        if self.chapters:
            self.w_chapter.current(0)

    def _read(self) -> None:
        self._stop()
        i = self.w_chapter.current()
        if self.chapters and i >= 0:
            title, text = self.chapters[i]
            self.text.delete("1.0", "end")
            self.text.insert("1.0", text)
            self.current_chapter = i
            self._say_all(sentences(text))
        else:
            self.current_chapter = None
            self._say_all(sentences(self.text.get("1.0", "end")))

    def _say_all(self, items: list[str]) -> None:
        # Se van pasando a la voz de pocas en pocas para poder detener al instante.
        self.queue_sentences = list(items)
        self.reading = True
        self._feed()

    def _feed(self) -> None:
        while self.queue_sentences and self.speaker._busy < 2:
            self.speaker.say(self.queue_sentences.pop(0))

    def _stop(self) -> None:
        self.queue_sentences = []
        self.reading = False
        self.speaker.stop()
        if self.renderer:
            self.renderer.set_expression("NEUTRAL", now_ms())

    def _toggle_full(self) -> None:
        self.fullscreen = not self.fullscreen
        self.top.attributes("-fullscreen", self.fullscreen)
        # Cara a cara: el avatar ocupa casi todo el alto de la pantalla.
        if self.fullscreen:
            h = max(VIEW[1], self.top.winfo_screenheight() - 160)
            self.view = (h * 3 // 4, h)
        else:
            self.view = VIEW
        self.caption.configure(wraplength=self.view[0])
        self._use(self.spec, self.folder)

    # ------------------------------------------------------------------ animación
    def _tick(self) -> None:
        if self._closed:
            return
        t = now_ms()
        for kind, data in self.speaker.poll():
            if kind == "start" and isinstance(data, str):
                self.v_caption.set(data)
                if isinstance(self.renderer, MuseRenderer):
                    self.renderer.speaking(data, t)
                elif self.renderer:
                    self.renderer.set_expression(expression_of(data), t)
            elif kind == "idle" and not self.queue_sentences:
                if self.reading and getattr(self, "current_chapter", None) is not None \
                        and self.current_chapter + 1 < len(self.chapters):
                    # Seguir con el capítulo siguiente.
                    self.w_chapter.current(self.current_chapter + 1)
                    self._read()
                else:
                    finished = self.reading
                    self.reading = False
                    if self.renderer:
                        self.renderer.set_expression("NEUTRAL", t)
                    if finished and isinstance(self.renderer, MuseRenderer):
                        self.renderer.set_state("milestone_level_up", t)
        if self.reading:
            self._feed()
        if t - self._sig_at > 2000 and not self.reading:
            # Avatares nuevos o editados en Infinito Avatares: recargar la lista.
            self._sig_at = t
            sig = self.store.signature()
            if sig != self._sig:
                self._sig = sig
                self._refresh_list()
        if self.renderer is not None:
            if self.placing is not None:
                frame = self.renderer.base or Image.new("RGB", self.view, (24, 26, 32))
            else:
                frame = self.renderer.frame(t, self.speaker.mouth_at(t))
            self._photo = ImageTk.PhotoImage(frame)
            self.canvas.configure(image=self._photo)
        self.top.after(40, self._tick)

    def close(self) -> None:
        self._closed = True
        self._save_name()
        self.speaker.close()
        self.top.destroy()



def run_avatar(book: Path | None = None) -> int:
    """Abre solo la ventana del avatar (opción --avatar)."""
    root = tk.Tk()
    root.withdraw()
    win = AvatarWindow(root, book=book)
    win.top.protocol("WM_DELETE_WINDOW", lambda: (win.close(), root.destroy()))
    root.mainloop()
    return 0
