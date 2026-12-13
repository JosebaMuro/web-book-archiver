"""Fascículos: partir EPUB/PDF grandes sin cortar capítulos."""

from src.cli import EXIT_OK, main
from src.volumes import (estimate_page_bytes, media_last_use, split_volumes, stale_volume_files, volume_stem,
                         volume_title)


def _page(i, text_len=1000, img=None):
    blocks = [{"type": "text", "tag": "p", "text": "x" * text_len}]
    if img:
        blocks.append({"type": "image", "path": f"media/{img}"})
    return {"url": f"https://a.org/{i}", "title": f"P{i}", "blocks": blocks}


def test_split_by_size_keeps_order_and_pages(tmp_path):
    media = tmp_path / "media"
    media.mkdir()
    for i in range(6):
        (media / f"i{i}.png").write_bytes(b"0" * 400_000)
    pages = [_page(i, img=f"i{i}.png") for i in range(6)]
    vols = split_volumes(pages, media, max_mb=1)
    assert [p for v in vols for p in v] == pages
    assert len(vols) == 3 and all(len(v) == 2 for v in vols)


def test_split_limits_and_disabled(tmp_path):
    pages = [_page(i) for i in range(10)]
    assert len(split_volumes(pages, tmp_path, max_mb=0)) == 1
    assert [len(v) for v in split_volumes(pages, tmp_path, max_mb=0, max_chapters=4)] == [4, 4, 2]
    huge = [_page(0, text_len=3_000_000), _page(1)]
    assert [len(v) for v in split_volumes(huge, tmp_path, max_mb=1)] == [1, 1]  # nunca se parte un capítulo


def test_repeated_image_counted_once_per_volume(tmp_path):
    (tmp_path / "logo.png").write_bytes(b"0" * 100_000)
    seen = set()
    a = estimate_page_bytes(_page(0, img="logo.png"), tmp_path, seen)
    b = estimate_page_bytes(_page(1, img="logo.png"), tmp_path, seen)
    assert a > 100_000 > b


def test_names_and_titles():
    assert volume_stem("web", 1, 1) == "web" and volume_title("T", 1, 1, 1, 9) == "T"
    assert volume_stem("web", 3, 16) == "web - volumen 3 de 16"
    assert volume_title("T", 2, 3, 11, 20) == "T — Volumen 2 de 3 (capítulos 11–20)"


def test_media_last_use_and_stale_files(tmp_path):
    vols = [[_page(0, img="a.png"), _page(1, img="b.png")], [_page(2, img="a.png")], [_page(3)]]
    assert media_last_use(vols) == {"a.png": 1, "b.png": 0}
    for name in ("web - volumen 1 de 3.pdf", "web - volumen 2 de 3.grafo.zip", "web_fasciculo_01.epub",
                 "web.epub", "web - copia.pdf", "otra - volumen 1 de 2.pdf"):
        (tmp_path / name).write_text("x")
    assert sorted(f.name for f in stale_volume_files(tmp_path, "web")) == [
        "web - volumen 1 de 3.pdf", "web - volumen 2 de 3.grafo.zip", "web_fasciculo_01.epub"]


def test_cli_writes_volumes_and_frees_work_data(site_url, tmp_path, capsys):
    assert main([site_url + "/", "-o", str(tmp_path), "-d", "0", "--engine", "static",
                 "--format", "epub,graph", "--volume-chapters", "1"]) == EXIT_OK
    out = capsys.readouterr().out
    epubs = sorted(p.name for p in tmp_path.glob("*.epub"))
    n = len(epubs)
    assert n >= 2 and all(f" - volumen {i} de {n}.epub" in name for i, name in enumerate(epubs, 1))
    assert len(list(tmp_path.glob("* - volumen * de *.grafo.zip"))) == n  # un grafo por volumen
    assert "Datos de trabajo borrados" in out
    assert not (tmp_path / "crawl_state.json").exists() and not (tmp_path / "media").exists()


def test_cli_keep_work_allows_rebuild(site_url, tmp_path):
    assert main([site_url + "/", "-o", str(tmp_path), "-d", "0", "--engine", "static",
                 "--format", "epub", "--volume-chapters", "1", "--conservar-trabajo"]) == EXIT_OK
    assert len(list(tmp_path.glob("* - volumen *.epub"))) >= 2
    assert (tmp_path / "crawl_state.json").exists()
    # Sin partir: un solo libro y se borran los volúmenes anteriores.
    assert main(["--rebuild", "-o", str(tmp_path), "--format", "epub", "--volume-mb", "0"]) == EXIT_OK
    assert len(list(tmp_path.glob("*.epub"))) == 1
    assert not list(tmp_path.glob("* - volumen *.epub"))
