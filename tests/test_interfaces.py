"""GUI, TUI y su lanzador de la CLI."""

import os
import sys
import time

import pytest

from src.crawler import UniversalDomainCrawler
from src.runner import CliRun, Options, cli_command, output_dir_for


def test_options_to_args(tmp_path):
    o = Options(url="ejemplo.com/docs", output_root=str(tmp_path), title="Guía", prefix="/docs/",
                formats={"pdf", "graph"}, no_av=True, restart=True)
    args = o.to_args()
    assert args[0] == "https://ejemplo.com/docs"
    assert args[1:3] == ["-o", str(tmp_path / "ejemplo_com")]
    assert "--format" in args and args[args.index("--format") + 1] == "graph,pdf"
    assert {"--no-av", "--no-resume"} <= set(args) and "--title" in args and "--prefix" in args
    whole = Options(url="https://a.org", output_root=str(tmp_path), whole_domain=True).to_args()
    assert "--whole-domain" in whole and "-n" not in whole


def test_output_dir_per_site(tmp_path):
    assert output_dir_for(tmp_path, "https://docs.x.com:8080/a").name == "docs_x_com_8080"


def test_stop_file_halts_crawl(site_url, tmp_path):
    stop = tmp_path / "stop.flag"
    stop.write_text("stop")
    c = UniversalDomainCrawler(start_url=site_url + "/", output_dir=tmp_path / "o", engine="static",
                               delay=0, logger=lambda m: None, stop_file=stop)
    assert c.crawl() == [] and c.interrupted


def test_cli_run_end_to_end(site_url, tmp_path):
    lines, codes = [], []
    opts = Options(url=site_url + "/", output_root=str(tmp_path), engine="static", delay=0, formats={"epub"})
    run = CliRun(opts.to_args(), lines.append, codes.append)
    deadline = time.time() + 120
    while not codes and time.time() < deadline:
        time.sleep(0.1)
    assert codes == [0], "\n".join(lines)
    assert any(l.startswith("[OK] EPUB") for l in lines)
    assert list(opts.output_dir().glob("*.epub"))
    assert run.stop_file and not os.path.exists(run.stop_file)


def test_cli_command_dev():
    assert cli_command()[-2:] == ["-m", "src"]


def test_tui_builds_args(tmp_path):
    pytest.importorskip("textual")
    import asyncio

    from src.tui import ArchiverTUI

    async def scenario():
        app = ArchiverTUI()
        async with app.run_test(size=(120, 40)) as pilot:
            app.query_one("#out").value = str(tmp_path)
            app.query_one("#url").value = "ejemplo.com"
            await pilot.click("#whole")
            await pilot.pause()
            assert app.query_one("#pages").disabled
            opts = app._options()
            assert opts.whole_domain and opts.output_dir() == tmp_path / "ejemplo_com"
            assert opts.formats == {"epub", "pdf"}
    asyncio.run(scenario())


@pytest.mark.skipif(not (os.environ.get("DISPLAY") or sys.platform.startswith("win")), reason="sin pantalla")
def test_gui_window_opens(tmp_path):
    tk = pytest.importorskip("tkinter")
    from src.gui import ArchiverWindow

    root = tk.Tk()
    try:
        win = ArchiverWindow(root)
        win.v_url.set("ejemplo.com")
        win.v_out.set(str(tmp_path))
        opts = win._options()
        assert opts.output_dir() == tmp_path / "ejemplo_com"
        root.update()
    finally:
        root.destroy()


def test_frozen_browsers_path_is_persistent(monkeypatch, tmp_path):
    from src import runtime_env

    monkeypatch.setattr(sys, "_MEIPASS", str(tmp_path / "_MEI123"), raising=False)
    monkeypatch.delenv("PLAYWRIGHT_BROWSERS_PATH", raising=False)
    monkeypatch.setenv("LOCALAPPDATA", str(tmp_path))
    monkeypatch.setenv("XDG_CACHE_HOME", str(tmp_path))
    runtime_env.configure_browsers()
    path = os.environ["PLAYWRIGHT_BROWSERS_PATH"]
    assert path != "0" and "_MEI123" not in path and path.endswith("ms-playwright")


def test_system_browser_fallback(monkeypatch, tmp_path):
    from src import fetchers

    fake = tmp_path / "msedge.exe"
    fake.write_text("")
    monkeypatch.setattr(fetchers, "system_browser_candidates", lambda: [str(tmp_path / "no"), str(fake)])
    assert fetchers.find_system_browser() == str(fake)
    assert fetchers._is_missing_browser(Exception("Executable doesn't exist at C:\\x\\chrome.exe"))
