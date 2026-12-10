package com.webbookarchiver.app

/**
 * Scripts que el navegador integrado ejecuta en cada página antes de leer el
 * HTML. Todos son tolerantes a fallos: si algo no existe, no hacen nada.
 */
internal object PageScripts {

    /** Título típico de las páginas de comprobación anti-bots que se resuelven solas. */
    val CHALLENGE_TITLE = Regex(
        "just a moment|un momento|checking your browser|comprobando (tu|su) navegador|attention required|" +
            "please wait|ddos-guard|verifying you are human|verificando que (eres|es) humano|security check",
        RegexOption.IGNORE_CASE,
    )

    const val TITLE = "document.title || ''"

    /**
     * Avisos de cookies y capas que tapan el contenido: primero se intenta
     * «Rechazar» (o «Aceptar» si no hay otra opción) dentro del aviso, después
     * se quitan los contenedores de consentimiento que queden y las capas fijas
     * que cubren la pantalla, y se devuelve el scroll a la página.
     * Devuelve el número de elementos tocados.
     */
    const val DISMISS_OVERLAYS = """
(function () {
  var n = 0;
  var CONSENT = /cookie|consent|gdpr|rgpd|cmp|didomi|onetrust|cookiebot|truste|qc-cmp|sp_message|usercentrics|privacy-banner|cc-window|cc-banner|iubenda|osano|klaro|termly|axeptio/i;
  var REJECT = /^(rechazar( todo| todas| cookies)?|rechazar y cerrar|no acepto|continuar sin aceptar|solo (las )?necesarias|solo esenciales|reject( all)?|decline( all)?|refuse( all)?|necessary only|only necessary|continue without accepting|deny)$/i;
  var ACCEPT = /^(aceptar( todo| todas| cookies| y cerrar| y continuar)?|acepto|de acuerdo|entendido|vale|ok|accept( all| all cookies| cookies)?|i accept|i agree|agree( and close)?|allow( all)?|got it|consent|consentir|continuar)$/i;
  var KNOWN = ['#onetrust-reject-all-handler', '.ot-pc-refuse-all-handler', '#didomi-notice-disagree-button',
    '.didomi-continue-without-agreeing', '#CybotCookiebotDialogBodyButtonDecline', '.fc-cta-do-not-consent',
    '.qc-cmp2-summary-buttons button[mode="secondary"]', '[data-testid="uc-deny-all-button"]', '.cmpboxbtnno',
    '#onetrust-accept-btn-handler', '#didomi-notice-agree-button', '#CybotCookiebotDialogBodyLevelButtonLevelOptinAllowAll',
    '.fc-cta-consent', '[data-testid="uc-accept-all-button"]', '.cmpboxbtnyes', '.cc-dismiss', '.cc-allow'];
  function visible(el) {
    if (!el || !el.getBoundingClientRect) return false;
    var r = el.getBoundingClientRect();
    if (r.width < 2 || r.height < 2) return false;
    var s = getComputedStyle(el);
    return s.visibility !== 'hidden' && s.display !== 'none' && s.opacity !== '0';
  }
  function label(el) { return ((el.innerText || el.value || el.getAttribute('aria-label') || '') + '').replace(/\s+/g, ' ').trim(); }
  function inConsent(el) {
    for (var p = el, i = 0; p && i < 12; p = p.parentElement, i++) {
      var key = (p.id || '') + ' ' + (typeof p.className === 'string' ? p.className : '') + ' ' + (p.getAttribute && (p.getAttribute('aria-label') || '') || '');
      if (CONSENT.test(key)) return true;
      if (p.getAttribute && (p.getAttribute('role') === 'dialog' || p.getAttribute('aria-modal') === 'true') && /cookie|privacidad|privacy|consent/i.test(p.innerText || '')) return true;
    }
    return false;
  }
  function tryClick(el) { try { el.click(); n++; return true; } catch (e) { return false; } }
  try {
    var done = false;
    for (var k = 0; k < KNOWN.length && !done; k++) {
      var el = document.querySelector(KNOWN[k]);
      if (visible(el)) done = tryClick(el);
    }
    if (!done) {
      var buttons = Array.prototype.slice.call(document.querySelectorAll('button, [role=button], a[href="#"], a:not([href]), input[type=button], input[type=submit]'));
      var cands = buttons.filter(function (b) { return visible(b) && label(b).length < 40 && inConsent(b); });
      var pick = cands.filter(function (b) { return REJECT.test(label(b)); })[0] || cands.filter(function (b) { return ACCEPT.test(label(b)); })[0];
      if (pick) tryClick(pick);
    }
    // Contenedores de consentimiento que sigan ahí.
    var all = document.querySelectorAll('body *');
    var vw = window.innerWidth || 1280, vh = window.innerHeight || 2000;
    for (var i = 0; i < all.length; i++) {
      var e = all[i];
      var s = getComputedStyle(e);
      if (s.position !== 'fixed' && s.position !== 'sticky') continue;
      if (s.display === 'none' || s.visibility === 'hidden') continue;
      // Menús y cajones de navegación (p. ej. el menú lateral de Materialize): nunca
      // se quitan, porque de sus enlaces sale el resto de páginas que se archivan.
      var key = (e.id || '') + ' ' + (typeof e.className === 'string' ? e.className : '');
      var consent = CONSENT.test(key);
      if (!consent && (e.tagName === 'NAV' || e.querySelectorAll('a[href]').length >= 10 ||
          /\b(sidenav|sidebar|drawer|navbar|menu)\b/i.test(key))) continue;
      var r = e.getBoundingClientRect();
      // Solo cuenta la parte que se ve: un cajón escondido fuera de la pantalla no tapa nada.
      var visW = Math.max(0, Math.min(r.right, vw) - Math.max(r.left, 0));
      var visH = Math.max(0, Math.min(r.bottom, vh) - Math.max(r.top, 0));
      if (visW * visH < 4) continue;
      var big = visW * visH > vw * vh * 0.3;
      var z = parseInt(s.zIndex, 10) || 0;
      var text = e.innerText || '';
      if (consent || /cookies/i.test(text.slice(0, 600)) && text.length < 1500 || (big && z >= 100 && text.length < 600)) {
        e.parentNode && e.parentNode.removeChild(e); n++;
      }
    }
    // Scroll bloqueado por el diálogo.
    [document.documentElement, document.body].forEach(function (el) {
      if (!el) return;
      var s = getComputedStyle(el);
      if (s.overflow === 'hidden' || s.overflowY === 'hidden' || s.position === 'fixed') {
        el.style.setProperty('overflow', 'auto', 'important');
        el.style.setProperty('position', 'static', 'important');
        n++;
      }
      el.classList && el.classList.remove('modal-open', 'no-scroll', 'noscroll', 'overflow-hidden');
    });
  } catch (e) {}
  return n;
})();
"""

    /**
     * Scroll hasta el final para que carguen las imágenes perezosas y, si
     * [rounds] > 0, sigue bajando mientras la página crezca (scroll infinito)
     * pulsando también los botones «Cargar más / Ver más». Al terminar pone
     * window.__wbaScrollDone = true.
     */
    fun scroll(rounds: Int, maxHeight: Int): String = """
(function () {
  window.__wbaScrollDone = false;
  if (!document.body) { window.__wbaScrollDone = true; return; }
  var MORE = /^(cargar más|ver más|mostrar más|más resultados|leer más|seguir leyendo|ver todo|mostrar todo|expandir|load more|show more|see more|read more|view more|more results|show all|expand)( .{0,20})?$/i;
  var step = Math.max(350, Math.floor((window.innerHeight || 900) * 0.85));
  var rounds = $rounds, maxH = $maxHeight, y = 0, lastH = 0, stall = 0;
  function height() { return Math.max(document.body.scrollHeight, document.documentElement ? document.documentElement.scrollHeight : 0); }
  function clickMore() {
    if (rounds <= 0) return 0;
    var c = 0;
    try {
      var d = document.querySelectorAll('details:not([open])');
      for (var i = 0; i < d.length; i++) { d[i].setAttribute('open', ''); c++; }
      var els = document.querySelectorAll('button, [role=button], a[href="#"], a[href^="javascript"], a:not([href])');
      for (var j = 0; j < els.length && c < 20; j++) {
        var el = els[j], t = (el.innerText || el.getAttribute('aria-label') || '').replace(/\s+/g, ' ').trim();
        if (t.length > 40 || !MORE.test(t) || (el.__wbaClicks || 0) >= 10) continue;
        if (el.getAttribute('aria-expanded') === 'true' || el.disabled) continue;
        var r = el.getBoundingClientRect(); if (r.width < 2 || r.height < 2) continue;
        el.__wbaClicks = (el.__wbaClicks || 0) + 1; el.click(); c++;
      }
    } catch (e) {}
    return c;
  }
  function finish() { window.scrollTo(0, 0); setTimeout(function () { window.__wbaScrollDone = true; }, 350); }
  function next() {
    var h = Math.min(height(), maxH);
    if (y < h) { window.scrollTo(0, y); y += step; setTimeout(next, 110); return; }
    if (rounds <= 0) { finish(); return; }
    rounds--;
    var clicked = clickMore();
    window.scrollTo(0, height());
    // Se da tiempo a que lleguen más elementos (scroll infinito / «cargar más»).
    setTimeout(function () {
      var nh = height();
      if (nh <= lastH && clicked === 0) stall++; else stall = 0;
      lastH = nh;
      if (stall >= 2 || nh >= maxH) { finish(); return; }
      next();
    }, 1200);
  }
  next();
})();
"""

    /**
     * Prepara el DOM para la extracción y devuelve su HTML:
     * - copia el contenido de los Shadow DOM abiertos (componentes web) dentro del elemento;
     * - sustituye los iframes del mismo origen por su contenido;
     * - fija como src las imágenes perezosas que solo tienen data-src.
     */
    const val SERIALIZE = """
(function () {
  try {
    function flatten(root, depth) {
      if (depth > 6) return;
      var els = root.querySelectorAll('*');
      for (var i = 0; i < els.length; i++) {
        var sr = els[i].shadowRoot;
        if (sr && sr.innerHTML && !els[i].__wbaFlat) {
          els[i].__wbaFlat = true;
          flatten(sr, depth + 1);
          var box = document.createElement('div');
          box.setAttribute('data-wba-shadow', '');
          box.innerHTML = sr.innerHTML;
          els[i].appendChild(box);
        }
      }
    }
    flatten(document, 0);
    var frames = document.querySelectorAll('iframe');
    for (var f = 0; f < frames.length; f++) {
      var doc = null;
      try { doc = frames[f].contentDocument; } catch (e) { doc = null; }
      if (doc && doc.body && (doc.body.innerText || '').trim().length > 40) {
        var div = document.createElement('div');
        div.setAttribute('data-wba-iframe', frames[f].src || '');
        div.innerHTML = doc.body.innerHTML;
        frames[f].parentNode.replaceChild(div, frames[f]);
      }
    }
    var imgs = document.querySelectorAll('img');
    var LAZY = ['data-src', 'data-lazy-src', 'data-original', 'data-url', 'data-lazy', 'data-hi-res-src'];
    for (var k = 0; k < imgs.length; k++) {
      var im = imgs[k], src = im.getAttribute('src') || '';
      if (src && src.indexOf('data:') !== 0 && !/blank|placeholder|spacer|pixel/i.test(src)) continue;
      for (var a = 0; a < LAZY.length; a++) {
        var v = im.getAttribute(LAZY[a]);
        if (v) { im.setAttribute('src', v); break; }
      }
    }
  } catch (e) {}
  return document.documentElement ? document.documentElement.outerHTML : '';
})();
"""
}
