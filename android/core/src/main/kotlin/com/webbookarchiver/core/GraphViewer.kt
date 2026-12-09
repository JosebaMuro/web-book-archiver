package com.webbookarchiver.core

// GENERADO a partir de src/grafo_viewer.html (no editar a mano: lo comprueba
// tests/test_graph.py). Visor HTML autocontenido del grafo de conocimiento.
internal object GraphViewer {
    const val TEMPLATE = """<!DOCTYPE html>
<html lang="es">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1">
<title>{{TITLE}} · Grafo de conocimiento</title>
<style>
  :root { --bg:#f8fafc; --fg:#0f172a; --muted:#64748b; --line:#cbd5e1; --panel:#ffffff; }
  @media (prefers-color-scheme: dark) { :root { --bg:#0b1220; --fg:#e2e8f0; --muted:#94a3b8; --line:#334155; --panel:#111a2e; } }
  * { box-sizing: border-box; }
  html, body { margin:0; height:100%; background:var(--bg); color:var(--fg); font:14px system-ui, -apple-system, "Segoe UI", Roboto, sans-serif; }
  #bar { position:fixed; top:0; left:0; right:0; display:flex; gap:8px; align-items:center; flex-wrap:wrap; padding:8px 10px; background:var(--panel); border-bottom:1px solid var(--line); z-index:2; }
  #bar h1 { font-size:15px; margin:0 8px 0 0; white-space:nowrap; overflow:hidden; text-overflow:ellipsis; max-width:40vw; }
  #q { flex:1; min-width:140px; padding:6px 8px; border:1px solid var(--line); border-radius:6px; background:var(--bg); color:var(--fg); }
  .f { display:flex; align-items:center; gap:3px; font-size:12px; color:var(--muted); white-space:nowrap; }
  .dot { width:10px; height:10px; border-radius:50%; display:inline-block; }
  canvas { position:fixed; inset:0; width:100%; height:100%; touch-action:none; cursor:grab; }
  #panel { position:fixed; right:10px; bottom:10px; width:min(360px, calc(100vw - 20px)); max-height:55vh; overflow:auto; background:var(--panel); border:1px solid var(--line); border-radius:10px; padding:12px; box-shadow:0 6px 24px rgba(0,0,0,.15); z-index:2; display:none; }
  #panel h2 { font-size:15px; margin:0 0 4px; }
  #panel .t { font-size:12px; color:var(--muted); margin-bottom:8px; }
  #panel a { color:#2563eb; word-break:break-all; }
  #panel ul { padding-left:18px; margin:6px 0; }
  #panel li { margin:2px 0; cursor:pointer; }
  #panel img, #panel video { max-width:100%; max-height:220px; display:block; margin:6px 0; background:#c8d0da; border-radius:6px; }
  #panel audio { width:100%; margin:6px 0; }
  #close { float:right; border:0; background:none; font-size:18px; cursor:pointer; color:var(--muted); }
  #stats { position:fixed; left:10px; bottom:10px; font-size:12px; color:var(--muted); z-index:2; }
</style>
</head>
<body>
<div id="bar">
  <h1 id="ttl"></h1>
  <input id="q" type="search" placeholder="Buscar en el grafo…">
  <span id="filters"></span>
</div>
<canvas id="c"></canvas>
<div id="panel"><button id="close" aria-label="Cerrar">×</button><div id="pc"></div></div>
<div id="stats"></div>
<script>
(function () {
  var G = /*GRAPH_DATA*/null;
  var TYPES = {
    page:    { name: "Páginas",    one: "Página",             color: "#2563eb" },
    section: { name: "Secciones",  one: "Sección",            color: "#0d9488" },
    concept: { name: "Conceptos",  one: "Concepto",           color: "#ea580c" },
    media:   { name: "Multimedia", one: "Archivo multimedia", color: "#9333ea" }
  };
  var EDGE = { links: "enlaza a", contains: "contiene", includes: "incluye", mentions: "menciona", related: "relacionado con", relation: "relación" };
  document.getElementById("ttl").textContent = G.title || "Grafo de conocimiento";

  var nodes = G.nodes.map(function (n, i) { return { d: n, i: i, x: 0, y: 0, vx: 0, vy: 0, deg: 0, adj: [] }; });
  var byId = {};
  nodes.forEach(function (n) { byId[n.d.id] = n; });
  var edges = [];
  G.edges.forEach(function (e) {
    var a = byId[e.source], b = byId[e.target];
    if (!a || !b) return;
    var E = { a: a, b: b, d: e };
    edges.push(E); a.deg++; b.deg++; a.adj.push(E); b.adj.push(E);
  });
  nodes.forEach(function (n, i) {
    var ang = i * 2.399963, r = 12 * Math.sqrt(i + 1);
    n.x = Math.cos(ang) * r; n.y = Math.sin(ang) * r;
    n.r = (n.d.type === "page" ? 7 : n.d.type === "concept" ? 5 : 4) + Math.min(10, Math.sqrt(n.deg) * 1.6);
  });

  var visible = { page: true, section: true, concept: true, media: true };
  var fbox = document.getElementById("filters");
  Object.keys(TYPES).forEach(function (t) {
    var count = nodes.filter(function (n) { return n.d.type === t; }).length;
    if (!count) return;
    var l = document.createElement("label"); l.className = "f";
    var c = document.createElement("input"); c.type = "checkbox"; c.checked = true;
    c.onchange = function () { visible[t] = c.checked; kick(0.3); };
    var dot = document.createElement("span"); dot.className = "dot"; dot.style.background = TYPES[t].color;
    l.appendChild(c); l.appendChild(dot); l.appendChild(document.createTextNode(TYPES[t].name + " (" + count + ")"));
    fbox.appendChild(l);
  });
  document.getElementById("stats").textContent = nodes.length + " nodos · " + edges.length + " relaciones";

  var cv = document.getElementById("c"), ctx = cv.getContext("2d");
  var W = 0, H = 0, dpr = 1, view = { x: 0, y: 0, k: 1 };
  function resize() {
    dpr = window.devicePixelRatio || 1; W = cv.clientWidth; H = cv.clientHeight;
    cv.width = W * dpr; cv.height = H * dpr; draw();
  }
  window.addEventListener("resize", resize);

  // ---- Disposición por fuerzas (repulsión en rejilla + muelles), con enfriamiento.
  var alpha = 1;
  function kick(a) { alpha = Math.max(alpha, a); loop(); }
  function shown(n) { return visible[n.d.type]; }
  function step() {
    var list = nodes.filter(shown), cell = 90, grid = {};
    list.forEach(function (n) {
      var k = Math.floor(n.x / cell) + "," + Math.floor(n.y / cell);
      (grid[k] || (grid[k] = [])).push(n);
    });
    list.forEach(function (n) {
      var gx = Math.floor(n.x / cell), gy = Math.floor(n.y / cell);
      for (var dx = -1; dx <= 1; dx++) for (var dy = -1; dy <= 1; dy++) {
        var arr = grid[(gx + dx) + "," + (gy + dy)]; if (!arr) continue;
        for (var j = 0; j < arr.length; j++) {
          var m = arr[j]; if (m === n) continue;
          var ddx = n.x - m.x, ddy = n.y - m.y, d2 = ddx * ddx + ddy * ddy + 0.01;
          if (d2 > cell * cell) continue;
          var f = 900 / d2; n.vx += ddx * f * 0.02; n.vy += ddy * f * 0.02;
        }
      }
      n.vx -= n.x * 0.0015; n.vy -= n.y * 0.0015; // gravedad hacia el centro
    });
    edges.forEach(function (e) {
      if (!shown(e.a) || !shown(e.b)) return;
      var dx = e.b.x - e.a.x, dy = e.b.y - e.a.y, d = Math.sqrt(dx * dx + dy * dy) || 1;
      var rest = e.d.type === "related" ? 70 : e.d.type === "links" ? 110 : 55;
      var f = (d - rest) / d * 0.04;
      e.a.vx += dx * f; e.a.vy += dy * f; e.b.vx -= dx * f; e.b.vy -= dy * f;
    });
    list.forEach(function (n) {
      if (n === dragNode) { n.vx = n.vy = 0; return; }
      n.vx *= 0.6; n.vy *= 0.6;
      n.x += Math.max(-30, Math.min(30, n.vx * alpha)); n.y += Math.max(-30, Math.min(30, n.vy * alpha));
    });
    alpha *= 0.985;
  }
  var running = false, fitted = false;
  // Encaja todo el grafo en la pantalla (una vez, cuando la disposición se asienta).
  function fit() {
    var list = nodes.filter(shown); if (!list.length) return;
    var x0 = 1e9, y0 = 1e9, x1 = -1e9, y1 = -1e9;
    list.forEach(function (n) { x0 = Math.min(x0, n.x); y0 = Math.min(y0, n.y); x1 = Math.max(x1, n.x); y1 = Math.max(y1, n.y); });
    var k = Math.min((W - 80) / Math.max(1, x1 - x0), (H - 140) / Math.max(1, y1 - y0));
    view.k = Math.max(0.1, Math.min(2.5, k));
    view.x = -(x0 + x1) / 2 * view.k; view.y = -(y0 + y1) / 2 * view.k + 25;
  }
  function loop() {
    if (running) return; running = true;
    (function frame() {
      for (var s = 0; s < 2; s++) step();
      draw();
      if (!fitted && alpha < 0.08) { fitted = true; fit(); }
      if (alpha > 0.02) requestAnimationFrame(frame); else running = false;
    })();
  }

  // ---- Dibujo
  var selected = null, query = "", hits = {};
  function toScreen(n) { return [ (n.x * view.k + view.x) + W / 2, (n.y * view.k + view.y) + H / 2 ]; }
  function draw() {
    ctx.setTransform(dpr, 0, 0, dpr, 0, 0);
    ctx.clearRect(0, 0, W, H);
    var near = {};
    if (selected) { near[selected.d.id] = 1; selected.adj.forEach(function (e) { near[e.a.d.id] = near[e.b.d.id] = 1; }); }
    var line = getComputedStyle(document.body).getPropertyValue("--line") || "#cbd5e1";
    edges.forEach(function (e) {
      if (!shown(e.a) || !shown(e.b)) return;
      var p = toScreen(e.a), q = toScreen(e.b);
      var hot = selected && (e.a === selected || e.b === selected);
      ctx.strokeStyle = hot ? "#f59e0b" : line; ctx.globalAlpha = selected && !hot ? 0.25 : 0.8;
      ctx.lineWidth = hot ? 2 : 1;
      ctx.beginPath(); ctx.moveTo(p[0], p[1]); ctx.lineTo(q[0], q[1]); ctx.stroke();
    });
    ctx.globalAlpha = 1;
    var fg = getComputedStyle(document.body).getPropertyValue("--fg") || "#0f172a";
    nodes.forEach(function (n) {
      if (!shown(n)) return;
      var p = toScreen(n), r = n.r * Math.sqrt(view.k);
      if (p[0] < -50 || p[1] < -50 || p[0] > W + 50 || p[1] > H + 50) return;
      var dim = (selected && !near[n.d.id]) || (query && !hits[n.d.id]);
      ctx.globalAlpha = dim ? 0.2 : 1;
      ctx.fillStyle = TYPES[n.d.type] ? TYPES[n.d.type].color : "#64748b";
      ctx.beginPath(); ctx.arc(p[0], p[1], r, 0, 6.2832); ctx.fill();
      if (n === selected || hits[n.d.id]) { ctx.strokeStyle = "#f59e0b"; ctx.lineWidth = 3; ctx.stroke(); }
      var showLabel = n === selected || near[n.d.id] || hits[n.d.id] || view.k > 1.6 || n.d.type === "page" ||
        (n.d.type === "concept" && view.k > 0.35) || (n.d.type === "section" && view.k > 0.9);
      if (showLabel && !dim) {
        ctx.fillStyle = fg; ctx.font = (n.d.type === "page" ? "600 " : "") + "12px system-ui, sans-serif";
        var label = String(n.d.label || ""); if (label.length > 40) label = label.slice(0, 39) + "…";
        ctx.fillText(label, p[0] + r + 3, p[1] + 4);
      }
    });
    ctx.globalAlpha = 1;
  }

  // ---- Panel de detalle
  var panel = document.getElementById("panel"), pc = document.getElementById("pc");
  function esc(s) { return String(s == null ? "" : s).replace(/[&<>"']/g, function (c) { return "&#" + c.charCodeAt(0) + ";"; }); }
  function select(n, center) {
    selected = n;
    if (!n) { panel.style.display = "none"; draw(); return; }
    var d = n.d, h = "<h2>" + esc(d.label) + "</h2><div class='t'>" + esc(TYPES[d.type] ? TYPES[d.type].one : d.type);
    if (d.kind) h += " · " + ({ image: "imagen", audio: "audio", video: "vídeo" }[d.kind] || d.kind);
    if (d.chapter) h += " · capítulo " + d.chapter;
    if (d.pages) h += " · en " + d.pages + " página(s)";
    h += "</div>";
    if (d.type === "media" && d.path) {
      if (d.kind === "image") h += "<img src='" + esc(d.path) + "' alt='" + esc(d.label) + "'>";
      else if (d.kind === "audio") h += "<audio controls src='" + esc(d.path) + "'></audio>";
      else h += "<video controls src='" + esc(d.path) + "'></video>";
      h += "<div><a href='" + esc(d.path) + "' target='_blank'>Abrir archivo</a></div>";
    }
    if (d.url) h += "<div><a href='" + esc(d.url) + "' target='_blank' rel='noopener'>" + esc(d.url) + "</a></div>";
    var groups = {};
    n.adj.forEach(function (e) {
      var other = e.a === n ? e.b : e.a, dir = e.a === n ? "→ " : "← ";
      var lbl = dir + (e.d.label || EDGE[e.d.type] || e.d.type);
      (groups[lbl] || (groups[lbl] = [])).push(other);
    });
    Object.keys(groups).sort().forEach(function (g) {
      h += "<div class='t' style='margin:8px 0 0'>" + esc(g) + " (" + groups[g].length + ")</div><ul>";
      groups[g].slice(0, 60).forEach(function (o) { h += "<li data-id='" + esc(o.d.id) + "'>" + esc(o.d.label) + "</li>"; });
      if (groups[g].length > 60) h += "<li>…</li>";
      h += "</ul>";
    });
    pc.innerHTML = h; panel.style.display = "block";
    if (center) { view.x = -n.x * view.k; view.y = -n.y * view.k; }
    draw();
  }
  pc.addEventListener("click", function (ev) {
    var id = ev.target && ev.target.getAttribute && ev.target.getAttribute("data-id");
    if (id && byId[id]) select(byId[id], true);
  });
  document.getElementById("close").onclick = function () { select(null); };

  document.getElementById("q").addEventListener("input", function (ev) {
    query = ev.target.value.trim().toLowerCase(); hits = {};
    var first = null, rank = { page: 0, concept: 1, section: 2, media: 3 };
    if (query) nodes.forEach(function (n) {
      if (String(n.d.label || "").toLowerCase().indexOf(query) >= 0) {
        hits[n.d.id] = 1;
        if (!first || (rank[n.d.type] || 9) < (rank[first.d.type] || 9)) first = n;
      }
    });
    if (first) select(first, true); else draw();
  });

  // ---- Ratón y pantalla táctil: mover, ampliar, arrastrar nodos y seleccionar.
  var dragNode = null, panning = null, moved = false, pointers = {}, pinch = null;
  function nodeAt(px, py) {
    var best = null, bd = 1e9;
    nodes.forEach(function (n) {
      if (!shown(n)) return;
      var p = toScreen(n), dx = p[0] - px, dy = p[1] - py, d = dx * dx + dy * dy, r = n.r * Math.sqrt(view.k) + 6;
      if (d < r * r && d < bd) { bd = d; best = n; }
    });
    return best;
  }
  cv.addEventListener("pointerdown", function (e) {
    cv.setPointerCapture(e.pointerId); pointers[e.pointerId] = [e.offsetX, e.offsetY]; moved = false;
    var ids = Object.keys(pointers);
    if (ids.length === 2) {
      var a = pointers[ids[0]], b = pointers[ids[1]];
      pinch = { d: Math.hypot(a[0] - b[0], a[1] - b[1]), k: view.k }; dragNode = null; panning = null; return;
    }
    dragNode = nodeAt(e.offsetX, e.offsetY);
    if (!dragNode) panning = [e.offsetX - view.x, e.offsetY - view.y];
  });
  cv.addEventListener("pointermove", function (e) {
    if (!pointers[e.pointerId]) return;
    var last = pointers[e.pointerId];
    if (Math.abs(e.offsetX - last[0]) + Math.abs(e.offsetY - last[1]) > 3) moved = true;
    pointers[e.pointerId] = [e.offsetX, e.offsetY];
    var ids = Object.keys(pointers);
    if (pinch && ids.length === 2) {
      var a = pointers[ids[0]], b = pointers[ids[1]];
      view.k = Math.max(0.1, Math.min(6, pinch.k * Math.hypot(a[0] - b[0], a[1] - b[1]) / pinch.d)); draw(); return;
    }
    if (dragNode) {
      dragNode.x = (e.offsetX - W / 2 - view.x) / view.k; dragNode.y = (e.offsetY - H / 2 - view.y) / view.k;
      kick(0.15);
    } else if (panning) { view.x = e.offsetX - panning[0]; view.y = e.offsetY - panning[1]; draw(); }
  });
  function up(e) {
    delete pointers[e.pointerId];
    if (Object.keys(pointers).length < 2) pinch = null;
    if (!moved) select(nodeAt(e.offsetX, e.offsetY), false);
    dragNode = null; panning = null;
  }
  cv.addEventListener("pointerup", up);
  cv.addEventListener("pointercancel", function (e) { delete pointers[e.pointerId]; pinch = null; dragNode = null; panning = null; });
  cv.addEventListener("wheel", function (e) {
    e.preventDefault();
    var k = Math.max(0.1, Math.min(6, view.k * (e.deltaY < 0 ? 1.15 : 1 / 1.15)));
    var mx = e.offsetX - W / 2, my = e.offsetY - H / 2;
    view.x = mx - (mx - view.x) * k / view.k; view.y = my - (my - view.y) * k / view.k; view.k = k; draw();
  }, { passive: false });

  resize();
  view.k = nodes.length > 400 ? 0.45 : nodes.length > 120 ? 0.7 : 1;
  loop();
})();
</script>
</body>
</html>
"""
}
