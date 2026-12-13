"""Interfaz de terminal (Textual) de Web Book Archiver: web-book-archiver --tui."""

from __future__ import annotations

import os
from pathlib import Path

from textual.app import App, ComposeResult
from textual.binding import Binding
from textual.containers import Horizontal, Vertical, VerticalScroll
from textual.widgets import Button, Checkbox, Footer, Header, Input, Label, RichLog, Select

from . import __app_name__, __version__
from .runner import CliRun, Options, default_output_root, open_path


class ArchiverTUI(App):
    TITLE = f"{__app_name__} {__version__}"
    SUB_TITLE = "Interfaz de terminal"
    CSS = """
    #form { height: auto; max-height: 60%; padding: 0 1; }
    .row { height: auto; }
    .row > Label { width: 22; padding: 1 1 0 0; }
    .row > Input { width: 1fr; }
    .small { width: 12; }
    #engine { width: 22; }
    #buttons { height: auto; padding: 1 1 0 1; }
    #buttons Button { margin-right: 1; }
    #status { padding: 0 1; color: $text-muted; }
    RichLog { border: round $primary; height: 1fr; margin: 0 1; }
    """
    BINDINGS = [
        Binding("ctrl+r", "start", "Archivar"),
        Binding("ctrl+s", "stop", "Detener"),
        Binding("ctrl+o", "open_folder", "Abrir carpeta"),
        Binding("ctrl+q", "quit", "Salir"),
    ]

    def __init__(self) -> None:
        super().__init__()
        self.run_: CliRun | None = None
        self.last_output: Path | None = None
        self.smoke_marker: str | None = None
        self.missing_browser = False

    def compose(self) -> ComposeResult:
        yield Header()
        with VerticalScroll(id="form"):
            with Horizontal(classes="row"):
                yield Label("Dirección web:")
                yield Input(placeholder="https://ejemplo.com/docs", id="url")
            with Horizontal(classes="row"):
                yield Label("Guardar en:")
                yield Input(str(default_output_root()), id="out")
            with Horizontal(classes="row"):
                yield Label("Título (opcional):")
                yield Input(id="title")
            with Horizontal(classes="row"):
                yield Label("Páginas / niveles:")
                yield Input("25", id="pages", classes="small", type="integer")
                yield Input("4", id="depth", classes="small", type="integer")
                yield Checkbox("Todo el dominio", id="whole")
            with Horizontal(classes="row"):
                yield Label("Prefijo / pausa (s):")
                yield Input(placeholder="/docs/", id="prefix")
                yield Input("0.8", id="delay", classes="small", type="number")
                yield Label(" Volúmenes (MB):")
                yield Input("500", id="volume", classes="small", type="number")
            with Horizontal(classes="row"):
                yield Label("Formatos:")
                yield Checkbox("EPUB", True, id="epub")
                yield Checkbox("PDF", True, id="pdf")
                yield Checkbox("Grafo", id="graph")
                yield Select([("Motor: auto", "auto"), ("Motor: Chromium", "browser"), ("Motor: Firefox", "firefox"),
                              ("Motor: estático", "static")], value="auto", allow_blank=False, id="engine")
            with Horizontal(classes="row"):
                yield Label("Opciones:")
                yield Checkbox("Subdominios", id="sub")
                yield Checkbox("Sin audio/vídeo", id="noav")
                yield Checkbox("Empezar de cero", id="restart")
                yield Checkbox("HTTPS no válido", id="insecure")
                yield Checkbox("Índice primero", True, id="index")
                yield Checkbox("Liberar espacio", True, id="free")
        with Horizontal(id="buttons"):
            yield Button("Archivar", variant="primary", id="start")
            yield Button("Detener", variant="error", id="stop", disabled=True)
            yield Button("Abrir carpeta", id="open")
            yield Button("Instalar Chromium", id="chromium")
        yield Label("Escribe una dirección y pulsa Archivar (Ctrl+R).", id="status")
        yield RichLog(id="log", wrap=True, markup=False, max_lines=5000)
        yield Footer()

    def on_mount(self) -> None:
        self.query_one("#url", Input).focus()
        marker = os.environ.get("WBA_UI_SMOKE")
        if marker:  # prueba automática para el CI (ver gui._smoke)
            self.smoke_marker = marker
            url = os.environ.get("WBA_UI_SMOKE_URL")
            if url:
                self.query_one("#url", Input).value = url
                self.query_one("#out", Input).value = os.environ.get(
                    "WBA_UI_SMOKE_OUT", str(Path(marker).parent / "tui-out"))
                self.query_one("#delay", Input).value = "0"
                self.query_one("#engine", Select).value = "static"
                self.set_timer(0.5, self.action_start)
            else:
                self.set_timer(1.5, lambda: self._finished(0))

    # -------------------------------------------------------------- helpers
    def _val(self, wid: str) -> str:
        return self.query_one(f"#{wid}", Input).value.strip()

    def _chk(self, wid: str) -> bool:
        return self.query_one(f"#{wid}", Checkbox).value

    def _status(self, text: str) -> None:
        self.query_one("#status", Label).update(text)

    def _options(self) -> Options | None:
        if not self._val("url"):
            self._status("[!] Escribe la dirección de la web.")
            return None
        formats = {f for f in ("epub", "pdf", "graph") if self._chk(f)}
        if not formats:
            self._status("[!] Elige al menos un formato.")
            return None
        try:
            pages, depth = int(self._val("pages") or 25), int(self._val("depth") or 4)
            delay = float(self._val("delay") or 0.8)
            volume = float(self._val("volume") or 500)
        except ValueError:
            self._status("[!] Revisa páginas, profundidad y pausa.")
            return None
        engine = self.query_one("#engine", Select).value
        return Options(url=self._val("url"), output_root=self._val("out"), title=self._val("title"),
                       max_pages=max(0, pages), max_depth=depth, whole_domain=self._chk("whole"),
                       prefix=self._val("prefix"), delay=max(0.0, delay),
                       engine=engine if isinstance(engine, str) else "auto", formats=formats,
                       subdomains=self._chk("sub"), no_av=self._chk("noav"),
                       restart=self._chk("restart"), insecure=self._chk("insecure"),
                       volume_mb=max(0.0, volume), index_order=self._chk("index"),
                       free_work=self._chk("free"))

    def _launch(self, args: list[str], status: str, stoppable: bool = True) -> None:
        if self.run_ and self.run_.running:
            return
        log = self.query_one("#log", RichLog)
        log.clear()
        self.missing_browser = False
        log.write(f"$ web-book-archiver {' '.join(args)}")
        def on_line(line: str) -> None:
            if "No se pudo iniciar Chromium" in line:
                self.missing_browser = True
            self.call_from_thread(log.write, line)

        self.run_ = CliRun(args, on_line,
                           lambda code: self.call_from_thread(self._finished, code), stoppable=stoppable)
        self.query_one("#start", Button).disabled = True
        stop = self.query_one("#stop", Button)
        stop.disabled = not stoppable
        stop.label = "Detener"
        self._status(status)

    def _finished(self, code: int) -> None:
        if self.smoke_marker:
            lines = [str(l.text) for l in self.query_one("#log", RichLog).lines]
            Path(self.smoke_marker).write_text(f"tui exit={code}\n" + "\n".join(lines), encoding="utf-8")
            self.exit()
            return
        self.query_one("#start", Button).disabled = False
        self.query_one("#stop", Button).disabled = True
        msgs = {0: "Terminado. Ctrl+O abre la carpeta con los libros.",
                2: "No se obtuvo contenido válido de esa web."}
        self._status(msgs.get(code, f"Terminó con errores (código {code}). Revisa el registro."))
        if self.missing_browser:
            self._status("Falta Chromium: pulsa «Instalar Chromium» y vuelve a archivar, o usa el motor estático.")

    # -------------------------------------------------------------- acciones
    def action_start(self) -> None:
        opts = self._options()
        if opts:
            self.last_output = opts.output_dir()
            self._launch(opts.to_args(), f"Archivando en {self.last_output} …")

    def action_stop(self) -> None:
        if not self.run_:
            return
        if self.run_.stop():
            self._status("Proceso terminado a la fuerza.")
        else:
            self.query_one("#stop", Button).label = "Forzar cierre"
            self._status("Deteniendo al acabar la página actual; se encuadernará lo descargado…")

    def action_open_folder(self) -> None:
        target = self.last_output if self.last_output and self.last_output.exists() else Path(
            self._val("out") or default_output_root())
        target.mkdir(parents=True, exist_ok=True)
        try:
            open_path(target)
            self._status(f"Carpeta: {target}")
        except OSError:
            self._status(f"Carpeta: {target}")

    def on_input_submitted(self, event: Input.Submitted) -> None:
        if event.input.id == "url":
            self.action_start()

    def on_checkbox_changed(self, event: Checkbox.Changed) -> None:
        if event.checkbox.id == "whole":
            for wid in ("pages", "depth"):
                self.query_one(f"#{wid}", Input).disabled = event.value

    def on_button_pressed(self, event: Button.Pressed) -> None:
        bid = event.button.id
        if bid == "start":
            self.action_start()
        elif bid == "stop":
            self.action_stop()
        elif bid == "open":
            self.action_open_folder()
        elif bid == "chromium":
            self._launch(["--install-browser"], "Descargando Chromium…", stoppable=False)

    async def action_quit(self) -> None:
        if self.run_ and self.run_.running:
            self.run_.stop()
            self.run_.stop()
        self.exit()


def run_tui() -> int:
    ArchiverTUI().run()
    return 0
