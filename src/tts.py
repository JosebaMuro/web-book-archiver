"""Voz del avatar en el escritorio, sin dependencias de Python.

- Windows: la síntesis de voz del sistema (System.Speech, SAPI 5) a través de un
  PowerShell oculto con un poco de C#. Avisa del inicio de cada palabra, así que
  la boca sigue a la voz como en Android.
- Linux: espeak-ng (o espeak) si está instalado; la boca sigue el tiempo
  estimado de cada letra.
- Sin motor: el avatar mueve la boca al ritmo estimado y muestra el texto.

Uso: ``say(texto)`` pone una frase en cola; ``mouth_at(ms)`` da la forma de la
boca; ``poll()`` devuelve los eventos ("start", texto) y ("idle", None).
"""

from __future__ import annotations

import queue
import shutil
import subprocess
import sys
import threading
import time
from pathlib import Path

from .avatar import MouthTrack, speech_text


def now_ms() -> float:
    return time.monotonic() * 1000


class Speaker:
    """Sin voz: solo el tiempo estimado de lectura (también la base de los demás)."""

    name = "Sin voz (solo subtítulos)"
    has_audio = False

    def __init__(self) -> None:
        self.rate = 1.0
        self.pitch = 1.0
        self.voice: str | None = None
        self.track: MouthTrack | None = None
        self.events: "queue.Queue[tuple[str, object]]" = queue.Queue()
        self._pending: "queue.Queue[str | None]" = queue.Queue()
        self._busy = 0
        self._lock = threading.Lock()
        self._stop = threading.Event()
        self._worker = threading.Thread(target=self._loop, daemon=True, name="voz-avatar")
        self._worker.start()

    # -- interfaz pública
    def voices(self) -> list[tuple[str, str]]:
        """(identificador, descripción) de las voces disponibles."""
        return []

    def configure(self, voice: str | None, rate: float, pitch: float) -> None:
        self.voice, self.rate, self.pitch = voice, rate, pitch

    def say(self, text: str) -> None:
        clean = speech_text(text).replace("\n", " ").strip()
        if not clean:
            return
        with self._lock:
            self._busy += 1
        self._pending.put(clean)

    @property
    def speaking(self) -> bool:
        return self._busy > 0

    def stop(self) -> None:
        self._stop.set()
        while True:
            try:
                self._pending.get_nowait()
            except queue.Empty:
                break
        with self._lock:
            self._busy = 0
        self.track = None
        self._cancel_current()

    def mouth_at(self, t: float):
        tr = self.track
        return tr.at(t) if tr else (0.0, 0.5)

    def poll(self) -> list[tuple[str, object]]:
        out = []
        while True:
            try:
                out.append(self.events.get_nowait())
            except queue.Empty:
                return out

    def close(self) -> None:
        self.stop()
        self._pending.put(None)

    # -- implementación
    def _loop(self) -> None:
        while True:
            text = self._pending.get()
            if text is None:
                return
            self._stop.clear()
            self.track = MouthTrack(text, now_ms(), self.rate * self._speed_factor())
            self.events.put(("start", text))
            try:
                self._speak(text)
            except Exception:  # noqa: BLE001 - un fallo de la voz no debe cerrar la ventana
                pass
            with self._lock:
                self._busy = max(0, self._busy - 1)
                idle = self._busy == 0
            if idle:
                self.track = None
                self.events.put(("idle", None))

    def _speed_factor(self) -> float:
        return 1.0

    def _speak(self, text: str) -> None:
        end = now_ms() + (self.track.duration if self.track else 0)
        while now_ms() < end and not self._stop.is_set():
            time.sleep(0.02)

    def _cancel_current(self) -> None:
        pass


class EspeakSpeaker(Speaker):
    """espeak-ng / espeak (Linux). La boca sigue el tiempo estimado."""

    def __init__(self, exe: str) -> None:
        self.exe = exe
        self.name = f"{exe.rsplit('/', 1)[-1]} (voz del sistema)"
        self.has_audio = True
        self._proc: subprocess.Popen | None = None
        super().__init__()

    def voices(self) -> list[tuple[str, str]]:
        try:
            out = subprocess.run([self.exe, "--voices"], capture_output=True, text=True, timeout=10).stdout
        except (OSError, subprocess.SubprocessError):
            return []
        found = []
        for line in out.splitlines()[1:]:
            parts = line.split()
            if len(parts) >= 4:
                lang, name = parts[1], parts[3]
                found.append((lang, f"{name} ({lang})"))
        found.sort(key=lambda v: (not v[0].startswith("es"), v[0]))
        return found

    def _speed_factor(self) -> float:
        # espeak a 175 palabras/min lee unas 16 letras/s en español (~62 ms/letra).
        return 68.0 / 62.0

    def _speak(self, text: str) -> None:
        wpm = str(int(175 * self.rate))
        pitch = str(int(min(max(50 * self.pitch, 0), 99)))
        cmd = [self.exe, "-v", self.voice or "es", "-s", wpm, "-p", pitch, "--", text]
        self._proc = subprocess.Popen(cmd, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
        self._proc.wait()
        self._proc = None

    def _cancel_current(self) -> None:
        p = self._proc
        if p is not None and p.poll() is None:
            p.terminate()


_SAPI = r"""
$ErrorActionPreference = 'Stop'
Add-Type -AssemblyName System.Speech
Add-Type -ReferencedAssemblies System.Speech -TypeDefinition @'
using System;
using System.Text;
using System.Speech.Synthesis;
public static class WbaVoz {
    static void Out(string s) { lock (typeof(WbaVoz)) { Console.Out.WriteLine(s); Console.Out.Flush(); } }
    public static void Run() {
        Console.InputEncoding = new UTF8Encoding(false);
        Console.OutputEncoding = new UTF8Encoding(false);
        var s = new SpeechSynthesizer();
        s.SetOutputToDefaultAudioDevice();
        s.SpeakStarted += (o, e) => Out("B");
        s.SpeakProgress += (o, e) => Out("W " + e.CharacterPosition + " " + e.CharacterCount);
        s.SpeakCompleted += (o, e) => Out("D");
        string line;
        while ((line = Console.In.ReadLine()) != null) {
            try {
                if (line.StartsWith("S ")) s.SpeakAsync(line.Substring(2));
                else if (line == "X") s.SpeakAsyncCancelAll();
                else if (line.StartsWith("R ")) s.Rate = int.Parse(line.Substring(2));
                else if (line.StartsWith("V ")) s.SelectVoice(line.Substring(2));
                else if (line == "L") {
                    foreach (var v in s.GetInstalledVoices())
                        if (v.Enabled) Out("L " + v.VoiceInfo.Culture.Name + "\t" + v.VoiceInfo.Name);
                    Out("L.");
                }
            } catch (Exception ex) { Out("E " + ex.Message); }
        }
    }
}
'@
[WbaVoz]::Run()
"""


class SapiSpeaker(Speaker):
    """Voces de Windows (SAPI 5) con aviso de cada palabra."""

    name = "Voces de Windows"
    has_audio = True

    def __init__(self) -> None:
        import tempfile

        # El guion va en un fichero: así la entrada estándar queda libre para las órdenes.
        script = Path(tempfile.gettempdir()) / "wba-voz.ps1"
        script.write_text(_SAPI, encoding="utf-8-sig")
        flags = getattr(subprocess, "CREATE_NO_WINDOW", 0)
        self._proc = subprocess.Popen(
            ["powershell", "-NoProfile", "-NonInteractive", "-ExecutionPolicy", "Bypass", "-File", str(script)],
            stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL,
            creationflags=flags,
        )
        self._lines: "queue.Queue[str]" = queue.Queue()
        self._voice_list: list[tuple[str, str]] | None = None
        self._current = ""
        threading.Thread(target=self._read, daemon=True, name="sapi").start()
        super().__init__()

    def _send(self, line: str) -> None:
        try:
            assert self._proc.stdin is not None
            self._proc.stdin.write((line + "\n").encode("utf-8"))
            self._proc.stdin.flush()
        except (OSError, AssertionError):
            pass

    def _read(self) -> None:
        assert self._proc.stdout is not None
        for raw in self._proc.stdout:
            line = raw.decode("utf-8", "replace").rstrip("\r\n")
            if line.startswith("W "):
                try:
                    _, pos, count = line.split()
                    start, end = int(pos), int(pos) + int(count)
                    text = self._current
                    while end < len(text) and not text[end].isalnum():
                        end += 1
                    self.track = MouthTrack(text[start:end], now_ms(), self.rate)
                except ValueError:
                    pass
            else:
                self._lines.put(line)

    def voices(self) -> list[tuple[str, str]]:
        if self._voice_list is None:
            self._send("L")
            found = []
            deadline = time.monotonic() + 8
            while time.monotonic() < deadline:
                try:
                    line = self._lines.get(timeout=0.5)
                except queue.Empty:
                    continue
                if line == "L.":
                    break
                if line.startswith("L "):
                    culture, _, name = line[2:].partition("\t")
                    found.append((name, f"{name} ({culture})"))
            found.sort(key=lambda v: ("(es" not in v[1], v[1]))
            self._voice_list = found
        return self._voice_list

    def configure(self, voice: str | None, rate: float, pitch: float) -> None:
        super().configure(voice, rate, pitch)
        # SAPI: -10..10; 1.0 = 0, 2.0 ≈ +10, 0.5 ≈ -10.
        import math

        self._send(f"R {int(max(-10, min(10, round(math.log2(max(rate, 0.1)) * 10))))}")
        if voice:
            self._send(f"V {voice}")

    def _speak(self, text: str) -> None:
        self._current = text
        while True:  # mensajes viejos de una frase cancelada
            try:
                self._lines.get_nowait()
            except queue.Empty:
                break
        self._send("S " + text)
        deadline = time.monotonic() + 5 + len(text) * 0.3
        while time.monotonic() < deadline and not self._stop.is_set():
            try:
                if self._lines.get(timeout=0.1) == "D":
                    return
            except queue.Empty:
                continue

    def _cancel_current(self) -> None:
        self._send("X")

    def close(self) -> None:
        super().close()
        try:
            self._proc.terminate()
        except OSError:
            pass


def create_speaker() -> Speaker:
    """El mejor motor de voz disponible en este equipo."""
    if sys.platform.startswith("win") and shutil.which("powershell"):
        try:
            return SapiSpeaker()
        except OSError:
            pass
    for exe in ("espeak-ng", "espeak"):
        path = shutil.which(exe)
        if path:
            return EspeakSpeaker(path)
    return Speaker()
