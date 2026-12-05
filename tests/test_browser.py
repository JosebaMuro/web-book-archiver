"""Pruebas con Chromium real. Se omiten si Playwright/Chromium no están disponibles."""

import os

import pytest

from src.crawler import UniversalDomainCrawler


def _browser_ok() -> bool:
    try:
        from playwright.sync_api import sync_playwright
        with sync_playwright() as p:
            kw = {"headless": True}
            if os.environ.get("WBA_BROWSER_PATH"):
                kw["executable_path"] = os.environ["WBA_BROWSER_PATH"]
            p.chromium.launch(**kw).close()
        return True
    except Exception:
        return False


pytestmark = pytest.mark.skipif(not _browser_ok(), reason="Chromium para Playwright no disponible")


def test_browser_renders_spa(site_url, tmp_path):
    c = UniversalDomainCrawler(site_url + "/", tmp_path, delay=0, engine="browser",
                               browser_path=os.environ.get("WBA_BROWSER_PATH"), logger=lambda m: None)
    pages = c.crawl()
    titles = [p["title"] for p in pages]
    assert "Página generada por JavaScript" in titles
    assert c.engine_used == "browser"
