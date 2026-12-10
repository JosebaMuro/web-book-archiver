import pytest

from src.urls import (
    ensure_scheme,
    normalize_prefix,
    normalize_url,
    path_in_prefix,
    root_domain,
    safe_filename,
    slugify,
    versioned_docs_prefix,
)


@pytest.mark.parametrize("raw,expected", [
    ("https://Ejemplo.COM/Docs/", "https://ejemplo.com/Docs"),
    ("https://ejemplo.com/a?utm_source=x&id=3#frag", "https://ejemplo.com/a?id=3"),
    ("https://ejemplo.com", "https://ejemplo.com/"),
    ("https://ejemplo.com/docs/index.html", "https://ejemplo.com/docs"),
    ("https://ejemplo.com/index.php?p=2", "https://ejemplo.com/index.php?p=2"),
    ("http://ejemplo.com:80/x", "http://ejemplo.com/x"),
    ("https://ejemplo.com:8443/x", "https://ejemplo.com:8443/x"),
    ("https://ejemplo.com/a?fbclid=1&gclid=2", "https://ejemplo.com/a"),
])
def test_normalize_url(raw, expected):
    assert normalize_url(raw) == expected


def test_normalize_is_idempotent():
    u = "https://ejemplo.com/a/b/?x=1&utm_medium=y#z"
    assert normalize_url(normalize_url(u)) == normalize_url(u)


@pytest.mark.parametrize("host,expected", [
    ("ejemplo.com", "ejemplo.com"),
    ("blog.ejemplo.com", "ejemplo.com"),
    ("a.b.ejemplo.co.uk", "ejemplo.co.uk"),
    ("www.bbc.co.uk", "bbc.co.uk"),
    ("127.0.0.1", "127.0.0.1"),
    ("localhost", "localhost"),
    ("usuario.github.io", "usuario.github.io"),
])
def test_root_domain(host, expected):
    assert root_domain(host) == expected


def test_prefix_matching():
    p = normalize_prefix("/docs/")
    assert p == "/docs"
    assert path_in_prefix("/docs", p)
    assert path_in_prefix("/docs/intro", p)
    assert not path_in_prefix("/docsxyz", p)
    assert not path_in_prefix("/blog", p)
    assert path_in_prefix("/lo-que-sea", normalize_prefix(None))
    assert normalize_prefix("guia") == "/guia"


def test_ensure_scheme():
    assert ensure_scheme("ejemplo.com/x") == "https://ejemplo.com/x"
    assert ensure_scheme("http://ejemplo.com") == "http://ejemplo.com"


def test_safe_filename_is_stable_and_safe():
    a = safe_filename("https://e.com/img/foto de prueba!.PNG?x=1", ".png")
    b = safe_filename("https://e.com/img/foto de prueba!.PNG?x=1", ".png")
    assert a == b
    assert a.endswith(".png")
    assert "/" not in a and " " not in a and "!" not in a
    assert safe_filename("https://e.com/", "jpg").startswith("asset_")


def test_slugify():
    assert slugify("ejemplo.com:8080") == "ejemplo_com_8080"
    assert slugify("???") == "archivo_web"


@pytest.mark.parametrize("url,expected", [
    ("https://docs.python.org/es/3.14/", "/es/3.14"),
    ("https://docs.python.org/pt-br/3.13/tutorial/index.html", "/pt-br/3.13"),
    ("https://docs.python.org/3/library/os.html", "/3"),
    ("https://x.readthedocs.io/en/latest/intro.html", "/en/latest"),
    ("https://ejemplo.com/v2/api", "/v2"),
    ("https://ejemplo.com/", None),
    ("https://ejemplo.com/es/blog/", None),
    ("https://ejemplo.com/2024/05/entrada", None),
    ("https://ejemplo.com/docs/v2/api", None),
    ("https://rsnstitchbank.org/stitch/couching-stitch", None),
])
def test_versioned_docs_prefix(url, expected):
    assert versioned_docs_prefix(url) == expected
