from bs4 import BeautifulSoup

from src.ad_filter import AdCleaner


def _soup(html):
    return BeautifulSoup(html, "lxml")


def test_is_ad_url_matches_by_host():
    c = AdCleaner()
    assert c.is_ad_url("https://securepubads.g.doubleclick.net/tag/js/gpt.js")
    assert c.is_ad_url("https://www.googletagmanager.com/gtm.js?id=1")
    assert c.is_ad_url("https://adservice.google.es/ddm")
    assert c.is_ad_url("https://www.facebook.com/tr?id=1")
    # Falsos positivos de la versión original (comparación por subcadena):
    assert not c.is_ad_url("https://ejemplo.com/articulo-sobre-taboola.com")
    assert not c.is_ad_url("https://www.facebook.com/travel")
    assert not c.is_ad_url("")
    assert not c.is_ad_url("https://ejemplo.com/foto.png")


def test_clean_removes_ads_and_structure_but_keeps_content():
    html = """
    <html><body>
      <header>Cabecera</header><nav>Menú</nav>
      <main>
        <article><header><h1>Título del artículo</h1></header>
          <p>Contenido real.</p>
          <div class="ad-banner">Compra</div>
          <div id="taboola-feed">Recomendado</div>
          <div class="cookie-consent">Cookies</div>
          <span>Publicidad</span>
          <p style="display: none">oculto</p>
          <p hidden>oculto2</p>
          <img src="https://pagead2.googlesyndication.com/x.gif">
          <div class="header-image">No es publicidad</div>
          <div class="download">Tampoco</div>
        </article>
      </main>
      <aside>Lateral</aside><footer>Pie</footer>
      <script>alert(1)</script>
    </body></html>
    """
    soup = AdCleaner().clean(_soup(html))
    text = soup.get_text(" ", strip=True)
    assert "Contenido real." in text
    assert "Título del artículo" in text  # <header> dentro de <article> se conserva
    for gone in ("Cabecera", "Menú", "Compra", "Recomendado", "Cookies", "Publicidad",
                 "oculto", "Lateral", "Pie", "alert"):
        assert gone not in text, gone
    assert "No es publicidad" in text
    assert "Tampoco" in text
    assert soup.find("img") is None


def test_long_article_with_ad_like_class_is_kept():
    long_text = "Texto largo. " * 60
    soup = AdCleaner().clean(_soup(f'<main><article class="promo">{long_text}</article></main>'))
    assert "Texto largo." in soup.get_text()
