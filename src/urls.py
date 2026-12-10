"""Utilidades de URL: normalización, alcance del rastreo y nombres de fichero seguros."""

from __future__ import annotations

import hashlib
import ipaddress
import os
import re
from urllib.parse import parse_qsl, urldefrag, urlencode, urlparse, urlunparse

SKIP_EXTENSIONS = {
    ".jpg", ".jpeg", ".png", ".gif", ".webp", ".svg", ".ico", ".bmp", ".tiff", ".avif",
    ".mp3", ".wav", ".ogg", ".m4a", ".aac", ".flac", ".opus",
    ".mp4", ".webm", ".ogv", ".mov", ".avi", ".mkv", ".m3u8",
    ".pdf", ".zip", ".rar", ".7z", ".tar", ".gz", ".exe", ".dmg", ".apk", ".msi", ".deb",
    ".css", ".js", ".json", ".xml", ".woff", ".woff2", ".ttf", ".eot", ".rss", ".atom",
}

TRACKING_QUERY_PARAMS = {
    "utm_source", "utm_medium", "utm_campaign", "utm_term", "utm_content", "utm_id",
    "fbclid", "gclid", "dclid", "msclkid", "mc_cid", "mc_eid", "_ga", "_gl",
    "ref", "source",
}

# Sufijos de segundo nivel habituales (no es la Public Suffix List completa,
# pero cubre los casos más comunes sin añadir dependencias).
MULTI_PART_SUFFIXES = {
    "co.uk", "org.uk", "ac.uk", "gov.uk", "me.uk", "ltd.uk", "plc.uk",
    "com.au", "net.au", "org.au", "edu.au", "gov.au",
    "com.br", "net.br", "org.br", "gov.br",
    "com.mx", "org.mx", "gob.mx", "edu.mx",
    "com.ar", "org.ar", "gob.ar", "edu.ar",
    "com.es", "org.es", "nom.es", "gob.es", "edu.es",
    "co.jp", "ne.jp", "or.jp", "ac.jp",
    "co.nz", "org.nz", "co.za", "org.za", "co.in", "org.in",
    "com.co", "com.pe", "com.ve", "com.uy", "com.ec", "cl.cl",
    "com.cn", "com.tw", "com.hk", "com.sg", "com.tr", "co.kr",
    "github.io", "gitlab.io", "netlify.app", "vercel.app", "pages.dev",
}

_INDEX_RE = re.compile(r"/index\.(?:html?|php|aspx?)$", re.IGNORECASE)


def ensure_scheme(url: str) -> str:
    """Añade ``https://`` si el usuario escribió la URL sin esquema."""
    url = url.strip()
    if not re.match(r"^[a-zA-Z][a-zA-Z0-9+.-]*://", url):
        url = "https://" + url
    return url


def normalize_url(url: str) -> str:
    """Forma canónica para deduplicar páginas.

    - Elimina el fragmento (``#...``) y los parámetros de seguimiento.
    - Pasa esquema y host a minúsculas y elimina el puerto por defecto.
    - Elimina la barra final y ``/index.html`` (sin query) para que
      ``/docs/``, ``/docs`` y ``/docs/index.html`` cuenten como la misma página.
    """
    clean_url, _ = urldefrag(url.strip())
    parsed = urlparse(clean_url)
    scheme = parsed.scheme.lower()
    netloc = parsed.netloc.lower()
    if (scheme == "http" and netloc.endswith(":80")) or (scheme == "https" and netloc.endswith(":443")):
        netloc = netloc.rsplit(":", 1)[0]

    filtered_query = [
        (k, v) for k, v in parse_qsl(parsed.query, keep_blank_values=True)
        if k.lower() not in TRACKING_QUERY_PARAMS
    ]
    new_query = urlencode(filtered_query)

    path = parsed.path or "/"
    if not new_query:
        path = _INDEX_RE.sub("/", path)
    if path != "/" and path.endswith("/"):
        path = path.rstrip("/") or "/"
    return urlunparse((scheme, netloc, path, parsed.params, new_query, ""))


def host_of(url: str) -> str:
    return (urlparse(url).hostname or "").lower()


def root_domain(host: str) -> str:
    """Dominio registrable aproximado: ``blog.ejemplo.co.uk`` -> ``ejemplo.co.uk``."""
    host = host.lower().strip(".")
    if not host:
        return host
    try:
        ipaddress.ip_address(host)
        return host
    except ValueError:
        pass
    labels = host.split(".")
    if len(labels) <= 2:
        return host
    if ".".join(labels[-2:]) in MULTI_PART_SUFFIXES:
        return ".".join(labels[-3:])
    return ".".join(labels[-2:])


def normalize_prefix(prefix: str | None) -> str:
    if not prefix:
        return ""
    prefix = "/" + prefix.strip().lstrip("/")
    return prefix.rstrip("/") or ""


_LANG_SEGMENT = re.compile(r"^[a-z]{2}(?:[-_][a-z]{2,4})?$", re.IGNORECASE)
_VERSION_SEGMENT = re.compile(
    r"^(?:v?\d{1,2}(?:\.\d+){0,3}(?:\.x)?|latest|stable|dev|main|master|current|nightly)$", re.IGNORECASE
)


def versioned_docs_prefix(url: str) -> str | None:
    """Prefijo de idioma/versión de una web de documentación, o ``None``.

    Webs como docs.python.org/es/3.14/ o x.readthedocs.io/en/latest/ enlazan desde
    cada página a todas sus versiones e idiomas; sin prefijo el rastreo se
    dispersa por ellas. ``/es/3.14/tutorial/`` -> ``/es/3.14``. Hace falta al menos
    un segmento de versión (``/es/blog/`` o ``/2024/05/`` no cuentan).
    """
    segments = [s for s in urlparse(url).path.split("/") if s]
    matched: list[str] = []
    has_version = False
    for seg in segments:
        if _VERSION_SEGMENT.match(seg):
            has_version = True
        elif not (_LANG_SEGMENT.match(seg) and "." not in seg and not has_version):
            break
        matched.append(seg)
        if len(matched) == 3:
            break
    if not has_version:
        return None
    # Se corta tras el último segmento de versión.
    while matched and not _VERSION_SEGMENT.match(matched[-1]):
        matched.pop()
    return "/" + "/".join(matched) if matched else None


def path_in_prefix(path: str, prefix: str) -> bool:
    """``/docs`` acepta ``/docs`` y ``/docs/...`` pero no ``/docsxyz``."""
    if not prefix:
        return True
    path = path or "/"
    return path == prefix or path.startswith(prefix + "/")


def has_skipped_extension(path: str) -> bool:
    return os.path.splitext(path.lower())[1] in SKIP_EXTENSIONS


def safe_filename(url: str, ext: str) -> str:
    """Nombre de fichero estable y seguro para un recurso descargado."""
    parsed = urlparse(url)
    base = os.path.basename(parsed.path)
    name = os.path.splitext(base)[0]
    safe_name = re.sub(r"[^a-zA-Z0-9_-]", "_", name)[:40].strip("_") or "asset"
    digest = hashlib.sha256(url.encode("utf-8")).hexdigest()[:12]
    if ext and not ext.startswith("."):
        ext = "." + ext
    return f"{safe_name}_{digest}{ext.lower()}"


def slugify(text: str) -> str:
    return re.sub(r"[^a-zA-Z0-9_-]+", "_", text).strip("_") or "archivo_web"
