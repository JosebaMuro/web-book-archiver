"""Interfaz gráfica (Tkinter) de Web Book Archiver."""

from __future__ import annotations

import os
import queue
import sys
import tkinter as tk
from pathlib import Path
from tkinter import filedialog, messagebox, ttk

from . import __app_name__, __version__
from .runner import CliRun, Options, default_output_root, manual_pdf, open_path

PAD = 6


class ArchiverWindow:
    def __init__(self, root: tk.Tk) -> None:
        self.root = root
        self.run: CliRun | None = None
        self.events: "queue.Queue[tuple[str, object]]" = queue.Queue()
        self.last_output: Path | None = None
        self.on_finished = None  # prueba automática (WBA_UI_SMOKE)
        self.missing_browser = False
        self.retry_after_install = False

        root.title(f"{__app_name__} {__version__}")
        root.minsize(720, 560)
        self._set_icon()
        style = ttk.Style(root)
        if not sys.platform.startswith("win") and "clam" in style.theme_names():
            style.theme_use("clam")
        style.configure("Accent.TButton", font=("TkDefaultFont", 10, "bold"))

        self.v_url = tk.StringVar()
        self.v_out = tk.StringVar(value=str(default_output_root()))
        self.v_title = tk.StringVar()
        self.v_pages = tk.IntVar(value=25)
        self.v_depth = tk.IntVar(value=4)
        self.v_whole = tk.BooleanVar(value=False)
        self.v_prefix = tk.StringVar()
        self.v_delay = tk.DoubleVar(value=0.8)
        self.v_engine = tk.StringVar(value="auto")
        self.v_epub = tk.BooleanVar(value=True)
        self.v_pdf = tk.BooleanVar(value=True)
        self.v_graph = tk.BooleanVar(value=False)
        self.v_sub = tk.BooleanVar(value=False)
        self.v_noav = tk.BooleanVar(value=False)
        self.v_restart = tk.BooleanVar(value=False)
        self.v_insecure = tk.BooleanVar(value=False)
        self.v_volume = tk.DoubleVar(value=500)
        self.v_index = tk.BooleanVar(value=True)
        self.v_free = tk.BooleanVar(value=True)
        self.v_status = tk.StringVar(value="Escribe la dirección de una web y pulsa «Archivar».")

        self._build_menu()
        self._build_form()
        self._build_log()
        root.protocol("WM_DELETE_WINDOW", self._on_close)
        root.after(100, self._drain)

    # ------------------------------------------------------------------ UI
    def _set_icon(self) -> None:
        base = Path(getattr(sys, "_MEIPASS", Path(__file__).resolve().parent.parent))
        for cand in (base / "icon.png", base / "packaging" / "icon.png"):
            if cand.exists():
                try:
                    self._icon = tk.PhotoImage(file=str(cand))
                    self.root.iconphoto(True, self._icon)
                except tk.TclError:
                    pass
                return

    def _build_menu(self) -> None:
        bar = tk.Menu(self.root)
        m_file = tk.Menu(bar, tearoff=False)
        m_file.add_command(label="Abrir carpeta de salida", command=self._open_output)
        m_file.add_command(label="Regenerar libros de la carpeta…", command=self._rebuild)
        m_file.add_separator()
        m_file.add_command(label="Salir", command=self._on_close)
        bar.add_cascade(label="Archivo", menu=m_file)
        m_tools = tk.Menu(bar, tearoff=False)
        m_tools.add_command(label="Avatar lector (leer libros en voz alta)…", command=self._open_avatar)
        m_tools.add_command(label="Infinito Avatares (crear avatares animados)…", command=self._open_infinito)
        m_tools.add_separator()
        m_tools.add_command(label="Instalar Chromium (webs con JavaScript)", command=self._install_browser)
        bar.add_cascade(label="Herramientas", menu=m_tools)
        m_help = tk.Menu(bar, tearoff=False)
        m_help.add_command(label="Manual de usuario (PDF)", command=self._open_manual)
        m_help.add_command(label="Acerca de", command=self._about)
        bar.add_cascade(label="Ayuda", menu=m_help)
        self.root.config(menu=bar)

    def _build_form(self) -> None:
        frm = ttk.Frame(self.root, padding=PAD * 2)
        frm.pack(fill="x")
        frm.columnconfigure(1, weight=1)

        ttk.Label(frm, text="Dirección web:").grid(row=0, column=0, sticky="w", pady=PAD)
        url = ttk.Entry(frm, textvariable=self.v_url)
        url.grid(row=0, column=1, columnspan=2, sticky="ew", pady=PAD)
        url.bind("<Return>", lambda _e: self._start())
        url.focus_set()

        ttk.Label(frm, text="Guardar en:").grid(row=1, column=0, sticky="w")
        ttk.Entry(frm, textvariable=self.v_out).grid(row=1, column=1, sticky="ew")
        ttk.Button(frm, text="Examinar…", command=self._choose_out).grid(row=1, column=2, padx=(PAD, 0))
        ttk.Label(frm, text="Se crea una subcarpeta por sitio; así se puede reanudar.",
                  foreground="#666").grid(row=2, column=1, sticky="w")

        ttk.Label(frm, text="Título del libro:").grid(row=3, column=0, sticky="w", pady=PAD)
        ttk.Entry(frm, textvariable=self.v_title).grid(row=3, column=1, columnspan=2, sticky="ew", pady=PAD)

        opts = ttk.LabelFrame(frm, text="Alcance", padding=PAD)
        opts.grid(row=4, column=0, columnspan=3, sticky="ew", pady=(PAD, 0))
        ttk.Label(opts, text="Páginas máx. (0 = sin límite):").grid(row=0, column=0, sticky="w")
        self.w_pages = ttk.Spinbox(opts, from_=0, to=100000, width=8, textvariable=self.v_pages)
        self.w_pages.grid(row=0, column=1, sticky="w", padx=PAD)
        ttk.Label(opts, text="Profundidad (-1 = sin límite):").grid(row=0, column=2, sticky="w")
        self.w_depth = ttk.Spinbox(opts, from_=-1, to=100, width=6, textvariable=self.v_depth)
        self.w_depth.grid(row=0, column=3, sticky="w", padx=PAD)
        ttk.Checkbutton(opts, text="Todo el dominio", variable=self.v_whole,
                        command=self._toggle_whole).grid(row=2, column=0, sticky="w", pady=(PAD, 0))
        ttk.Label(opts, text="Solo la ruta (prefijo):").grid(row=1, column=0, sticky="w", pady=(PAD, 0))
        ttk.Entry(opts, textvariable=self.v_prefix, width=18).grid(row=1, column=1, sticky="w", padx=PAD, pady=(PAD, 0))
        ttk.Label(opts, text="Pausa entre páginas (s):").grid(row=1, column=2, sticky="w", pady=(PAD, 0))
        ttk.Spinbox(opts, from_=0, to=60, increment=0.1, width=6, textvariable=self.v_delay).grid(
            row=1, column=3, sticky="w", padx=PAD, pady=(PAD, 0))
        ttk.Checkbutton(opts, text="Incluir subdominios", variable=self.v_sub).grid(
            row=2, column=1, columnspan=2, sticky="w", padx=PAD, pady=(PAD, 0))
        ttk.Checkbutton(opts, text="Índice primero (URLs ordenadas, capítulos correlativos)",
                        variable=self.v_index).grid(row=2, column=3, columnspan=2, sticky="w", padx=PAD, pady=(PAD, 0))

        outs = ttk.LabelFrame(frm, text="Resultado y motor", padding=PAD)
        outs.grid(row=5, column=0, columnspan=3, sticky="ew", pady=(PAD, 0))
        ttk.Checkbutton(outs, text="EPUB", variable=self.v_epub).grid(row=0, column=0, sticky="w")
        ttk.Checkbutton(outs, text="PDF", variable=self.v_pdf).grid(row=0, column=1, sticky="w", padx=PAD)
        ttk.Checkbutton(outs, text="Grafo de conocimiento", variable=self.v_graph).grid(row=0, column=2, sticky="w", padx=PAD)
        ttk.Label(outs, text="Motor:").grid(row=0, column=3, sticky="e", padx=(PAD * 3, PAD))
        ttk.Combobox(outs, textvariable=self.v_engine, values=("auto", "browser", "firefox", "static"),
                     state="readonly", width=9).grid(row=0, column=4, sticky="w")
        ttk.Checkbutton(outs, text="Sin audio/vídeo", variable=self.v_noav).grid(row=1, column=0, sticky="w", pady=(PAD, 0))
        ttk.Checkbutton(outs, text="Empezar de cero (no reanudar)", variable=self.v_restart).grid(
            row=1, column=1, columnspan=2, sticky="w", padx=PAD, pady=(PAD, 0))
        ttk.Checkbutton(outs, text="Aceptar certificados no válidos", variable=self.v_insecure).grid(
            row=1, column=3, columnspan=2, sticky="w", padx=PAD, pady=(PAD, 0))
        ttk.Label(outs, text="Volúmenes de máx. (MB, 0 = uno solo):").grid(
            row=2, column=0, columnspan=2, sticky="w", pady=(PAD, 0))
        ttk.Spinbox(outs, from_=0, to=100000, increment=50, width=8, textvariable=self.v_volume).grid(
            row=2, column=2, sticky="w", padx=PAD, pady=(PAD, 0))
        ttk.Checkbutton(outs, text="Liberar espacio al terminar cada volumen", variable=self.v_free).grid(
            row=2, column=3, columnspan=2, sticky="w", padx=PAD, pady=(PAD, 0))

        btns = ttk.Frame(frm)
        btns.grid(row=6, column=0, columnspan=3, sticky="ew", pady=(PAD * 2, 0))
        self.b_start = ttk.Button(btns, text="Archivar", style="Accent.TButton", command=self._start)
        self.b_start.pack(side="left")
        self.b_stop = ttk.Button(btns, text="Detener", command=self._stop, state="disabled")
        self.b_stop.pack(side="left", padx=PAD)
        ttk.Button(btns, text="Abrir carpeta", command=self._open_output).pack(side="left")
        self.progress = ttk.Progressbar(btns, mode="indeterminate", length=160)
        self.progress.pack(side="right")

    def _build_log(self) -> None:
        box = ttk.Frame(self.root, padding=(PAD * 2, 0, PAD * 2, PAD))
        box.pack(fill="both", expand=True)
        self.log = tk.Text(box, height=12, wrap="word", state="disabled",
                           font=("Consolas", 9) if sys.platform.startswith("win") else ("Monospace", 9))
        sb = ttk.Scrollbar(box, command=self.log.yview)
        self.log.configure(yscrollcommand=sb.set)
        self.log.pack(side="left", fill="both", expand=True)
        sb.pack(side="right", fill="y")
        self.log.tag_configure("ok", foreground="#1a7f37")
        self.log.tag_configure("err", foreground="#c62828")
        ttk.Label(self.root, textvariable=self.v_status, padding=(PAD * 2, 0, PAD * 2, PAD)).pack(fill="x")

    # ------------------------------------------------------------ acciones
    def _toggle_whole(self) -> None:
        state = "disabled" if self.v_whole.get() else "normal"
        self.w_pages.configure(state=state)
        self.w_depth.configure(state=state)

    def _choose_out(self) -> None:
        d = filedialog.askdirectory(initialdir=self.v_out.get() or str(Path.home()))
        if d:
            self.v_out.set(d)

    def _options(self) -> Options | None:
        url = self.v_url.get().strip()
        if not url:
            messagebox.showwarning(__app_name__, "Escribe la dirección de la web que quieres archivar.")
            return None
        formats = {f for f, v in (("epub", self.v_epub), ("pdf", self.v_pdf), ("graph", self.v_graph)) if v.get()}
        if not formats:
            messagebox.showwarning(__app_name__, "Elige al menos un formato (EPUB, PDF o grafo).")
            return None
        try:
            pages, depth, delay = int(self.v_pages.get()), int(self.v_depth.get()), float(self.v_delay.get())
            volume = float(self.v_volume.get())
        except (tk.TclError, ValueError):
            messagebox.showwarning(__app_name__, "Revisa los números de páginas, profundidad y pausa.")
            return None
        return Options(url=url, output_root=self.v_out.get().strip(), title=self.v_title.get(),
                       max_pages=max(0, pages), max_depth=depth, whole_domain=self.v_whole.get(),
                       prefix=self.v_prefix.get(), delay=max(0.0, delay), engine=self.v_engine.get(),
                       formats=formats, subdomains=self.v_sub.get(), no_av=self.v_noav.get(),
                       restart=self.v_restart.get(), insecure=self.v_insecure.get(),
                       volume_mb=max(0.0, volume), index_order=self.v_index.get(),
                       free_work=self.v_free.get())

    def _launch(self, args: list[str], status: str, stoppable: bool = True) -> None:
        if self.run and self.run.running:
            return
        self.missing_browser = False
        self._clear_log()
        self._append(f"$ web-book-archiver {' '.join(args)}\n")
        self.run = CliRun(args, lambda line: self.events.put(("line", line)),
                          lambda code: self.events.put(("exit", code)), stoppable=stoppable)
        self.b_start.configure(state="disabled")
        self.b_stop.configure(state="normal" if stoppable else "disabled", text="Detener")
        self.progress.start(12)
        self.v_status.set(status)

    def _start(self) -> None:
        opts = self._options()
        if opts is None:
            return
        self.last_output = opts.output_dir()
        self._launch(opts.to_args(), f"Archivando… (carpeta: {self.last_output})")

    def _rebuild(self) -> None:
        d = filedialog.askdirectory(title="Carpeta con crawl_state.json",
                                    initialdir=self.v_out.get() or str(Path.home()))
        if not d:
            return
        self.last_output = Path(d)
        formats = ",".join(sorted({f for f, v in (("epub", self.v_epub), ("pdf", self.v_pdf),
                                                  ("graph", self.v_graph)) if v.get()} or {"epub", "pdf"}))
        args = ["--rebuild", "-o", d, "--format", formats, "--volume-mb", f"{max(0.0, float(self.v_volume.get())):g}"]
        if not self.v_free.get():
            args.append("--conservar-trabajo")
        if self.v_title.get().strip():
            args += ["--title", self.v_title.get().strip()]
        self._launch(args, "Regenerando libros…", stoppable=False)

    def _open_avatar(self, book: Path | None = None) -> None:
        try:
            from .avatar_gui import AvatarWindow
        except ImportError as e:  # Pillow sin soporte de Tk
            messagebox.showerror(__app_name__, f"El avatar no está disponible: {e}")
            return
        if book is None and self.last_output is not None:
            books = sorted(Path(self.last_output).glob("*.epub")) if Path(self.last_output).is_dir() else []
            book = books[0] if books else None
        AvatarWindow(self.root, book=book)

    def _open_infinito(self) -> None:
        try:
            from .avatar import AvatarStore
            from .muse import open_editor, shared_editor
            ed = shared_editor(AvatarStore().root)
            if ed.exe is None:
                raise FileNotFoundError("este paquete no lleva Infinito Avatares")
            open_editor(ed)
        except (ImportError, OSError, RuntimeError, TimeoutError) as e:
            messagebox.showerror(__app_name__, f"No se pudo abrir Infinito Avatares: {e}")

    def _install_browser(self) -> None:
        self._launch(["--install-browser"], "Descargando Chromium…", stoppable=False)

    def _stop(self) -> None:
        if not self.run:
            return
        if self.run.stop():
            self.v_status.set("Proceso terminado a la fuerza.")
        else:
            self.b_stop.configure(text="Forzar cierre")
            self.v_status.set("Deteniendo al acabar la página actual; se encuadernará lo descargado…")

    def _open_output(self) -> None:
        target = self.last_output if self.last_output and self.last_output.exists() else Path(self.v_out.get() or default_output_root())
        target.mkdir(parents=True, exist_ok=True)
        open_path(target)

    def _open_manual(self) -> None:
        pdf = manual_pdf()
        if pdf:
            open_path(pdf)
        else:
            messagebox.showinfo(__app_name__, "No se encuentra el manual en PDF en esta instalación.")

    def _about(self) -> None:
        messagebox.showinfo(__app_name__, f"{__app_name__} {__version__}\n\n"
                            "Archiva sitios web en EPUB, PDF y grafo de conocimiento para leer sin conexión.\n\n"
                            "También: web-book-archiver --tui (terminal) y la línea de comandos.")

    # --------------------------------------------------------------- log
    def _clear_log(self) -> None:
        self.log.configure(state="normal")
        self.log.delete("1.0", "end")
        self.log.configure(state="disabled")

    def _append(self, text: str) -> None:
        tag = ()
        if text.startswith("[OK]"):
            tag = ("ok",)
        elif text.startswith("[!]") or text.startswith("error"):
            tag = ("err",)
        at_end = self.log.yview()[1] >= 0.999
        self.log.configure(state="normal")
        self.log.insert("end", text, tag)
        if int(self.log.index("end-1c").split(".")[0]) > 5000:
            self.log.delete("1.0", "1000.0")
        self.log.configure(state="disabled")
        if at_end:
            self.log.see("end")

    def _drain(self) -> None:
        try:
            while True:
                kind, value = self.events.get_nowait()
                if kind == "line":
                    if "No se pudo iniciar Chromium" in str(value):
                        self.missing_browser = True
                    self._append(f"{value}\n")
                else:
                    self._finished(int(value))  # type: ignore[arg-type]
        except queue.Empty:
            pass
        self.root.after(100, self._drain)

    def _finished(self, code: int) -> None:
        if self.on_finished:
            self.on_finished(code)
        self.progress.stop()
        self.b_start.configure(state="normal")
        self.b_stop.configure(state="disabled", text="Detener")
        msgs = {0: "Terminado. Pulsa «Abrir carpeta» para ver los libros.",
                2: "No se obtuvo contenido válido de esa web."}
        self.v_status.set(msgs.get(code, f"Terminó con errores (código {code}). Revisa el registro."))
        if self.retry_after_install:
            self.retry_after_install = False
            if code == 0:
                self.root.after(300, self._start)
            return
        if self.missing_browser and not self.on_finished and messagebox.askyesno(
                __app_name__, "No se encontró ningún navegador (Chromium, Edge, Chrome ni Firefox).\n\n"
                "¿Descargarlo ahora (unos 150 MB, solo una vez) y volver a archivar?\n"
                "También puedes elegir el motor «static» (sin JavaScript)."):
            self.retry_after_install = True
            self._install_browser()

    def _on_close(self) -> None:
        if self.run and self.run.running:
            if not messagebox.askyesno(__app_name__, "Hay un archivado en marcha. ¿Detenerlo y salir?\n"
                                       "El progreso guardado se puede reanudar después."):
                return
            self.run.stop()
            self.run.stop()
        self.root.destroy()


def _smoke(win: ArchiverWindow, marker: str) -> None:
    """Prueba automática para el CI: WBA_UI_SMOKE=<fichero> abre la ventana y, si hay
    WBA_UI_SMOKE_URL, archiva esa web (motor estático) y escribe el código de salida."""
    url = os.environ.get("WBA_UI_SMOKE_URL")

    def done(code: int) -> None:
        Path(marker).write_text(f"gui exit={code}\n" + win.log.get("1.0", "end"), encoding="utf-8")
        win.root.after(200, win.root.destroy)

    if not url:
        win.root.after(1500, lambda: done(0))
        return
    win.v_url.set(url)
    win.v_out.set(os.environ.get("WBA_UI_SMOKE_OUT", str(Path(marker).parent / "gui-out")))
    win.v_engine.set("static")
    win.v_delay.set(0)
    win.on_finished = done
    win.root.after(500, win._start)


def run_gui() -> int:
    root = tk.Tk()
    win = ArchiverWindow(root)
    marker = os.environ.get("WBA_UI_SMOKE")
    if marker:
        _smoke(win, marker)
    root.mainloop()
    return 0
