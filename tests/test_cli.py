import pytest

from src.cli import EXIT_NO_CONTENT, EXIT_OK, EXIT_USAGE, main


def test_version(capsys):
    with pytest.raises(SystemExit) as exc:
        main(["--version"])
    assert exc.value.code == 0
    assert "Web Book Archiver" in capsys.readouterr().out


def test_missing_url_is_usage_error(capsys):
    assert main([]) == EXIT_USAGE


def test_invalid_numbers_rejected():
    with pytest.raises(SystemExit):
        main(["https://e.com", "-n", "-1"])
    with pytest.raises(SystemExit):
        main(["https://e.com", "-d", "-1"])


def test_end_to_end_static_epub_and_pdf(site_url, tmp_path, capsys):
    pytest.importorskip("weasyprint")
    code = main([site_url + "/", "-o", str(tmp_path), "-d", "0", "--engine", "static", "-q",
                 "--title", "Mi libro"])
    out = capsys.readouterr().out
    assert code == EXIT_OK, out
    epubs = list(tmp_path.glob("*.epub"))
    pdfs = list(tmp_path.glob("*.pdf"))
    assert len(epubs) == 1 and len(pdfs) == 1
    assert pdfs[0].read_bytes().startswith(b"%PDF")


def test_rebuild_from_state(site_url, tmp_path):
    assert main([site_url + "/", "-o", str(tmp_path), "-d", "0", "--engine", "static", "-q",
                 "--format", "epub", "--conservar-trabajo"]) == EXIT_OK
    for f in tmp_path.glob("*.epub"):
        f.unlink()
    assert main(["--rebuild", "-o", str(tmp_path), "--format", "epub", "-q"]) == EXIT_OK
    assert list(tmp_path.glob("*.epub"))


def test_rebuild_without_state(tmp_path):
    assert main(["--rebuild", "-o", str(tmp_path)]) == EXIT_NO_CONTENT


def test_no_content(site_url, tmp_path):
    assert main([site_url + "/spa.html", "-o", str(tmp_path), "-d", "0", "--engine", "static",
                 "--max-depth", "0", "-q"]) == EXIT_NO_CONTENT


def test_work_data_removed_after_run(site_url, tmp_path):
    assert main([site_url + "/", "-o", str(tmp_path), "-d", "0", "--engine", "static", "-q",
                 "--format", "epub"]) == EXIT_OK
    assert list(tmp_path.glob("*.epub"))
    assert not (tmp_path / "crawl_state.json").exists() and not (tmp_path / "media").exists()
