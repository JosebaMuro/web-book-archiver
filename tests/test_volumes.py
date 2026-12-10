"""Fascículos: partir EPUB/PDF grandes sin cortar capítulos."""

from src.cli import EXIT_OK, main
from src.volumes import estimate_page_bytes, split_volumes, volume_stem, volume_title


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
    assert volume_stem("web", 3, 16) == "web_fasciculo_03"
    assert volume_title("T", 2, 3, 11, 20) == "T — Fascículo 2 de 3 (capítulos 11–20)"


def test_cli_writes_volumes(site_url, tmp_path):
    assert main([site_url + "/", "-o", str(tmp_path), "-d", "0", "--engine", "static",
                 "--format", "epub", "--volume-chapters", "1"]) == EXIT_OK
    epubs = sorted(p.name for p in tmp_path.glob("*.epub"))
    assert len(epubs) >= 2 and all("_fasciculo_" in n for n in epubs)
    # Sin partir: un solo libro y se borran los fascículos anteriores.
    assert main(["--rebuild", "-o", str(tmp_path), "--format", "epub", "--volume-mb", "0"]) == EXIT_OK
    assert [p.name for p in tmp_path.glob("*.epub")] == ["127_0_0_1_" + site_url.rsplit(":", 1)[1] + ".epub"] or \
        len(list(tmp_path.glob("*_fasciculo_*.epub"))) == 0
