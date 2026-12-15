# Documentación Técnica — Web Book Archiver

Versión 1.6.0

## 1. Arquitectura del sistema

```text
web-book-archiver/
├── main.py                    # Punto de entrada (delegado en src/cli.py)
├── requirements.txt           # Dependencias de ejecución
├── requirements-dev.txt       # + pytest y PyInstaller
├── pyproject.toml             # Metadatos; instala el comando "web-book-archiver"
├── src/
│   ├── __init__.py            # __version__
│   ├── __main__.py            # python -m src
│   ├── cli.py                 # argparse, validación, orquestación y códigos de salida
│   ├── urls.py                # Normalización de URL, alcance, nombres de fichero
│   ├── ad_filter.py           # Motor heurístico de detección y poda de publicidad/ruido
│   ├── fetchers.py            # Motores de descarga: BrowserFetcher (Playwright) y StaticFetcher (urllib)
│   ├── extractor.py           # HTML -> bloques tipados (función pura, sin red)
│   ├── crawler.py             # Cola BFS, robots.txt, medios, deduplicación y reanudación
│   ├── builders.py            # Generadores EPUB 3 y PDF (WeasyPrint)
│   └── runtime_env.py         # Configuración de fuentes en los ejecutables empaquetados
├── tests/                     # 60 pruebas pytest + sitio web de prueba (fixtures/site)
├── scripts/                   # install.sh, install.bat, install_termux.sh
├── packaging/                 # PyInstaller, .deb, .run, AppImage, MSI, fuentes DejaVu, icono
├── android/                   # App Android nativa en Kotlin (ver apartado 7)
├── .github/workflows/build.yml# CI: tests + paquetes Linux y Windows + Release
└── docs/
```

Dependencias: `playwright`, `beautifulsoup4`, `lxml`, `ebooklib`, `weasyprint`.
Playwright y WeasyPrint se importan de forma diferida: si faltan, la herramienta sigue
funcionando con el motor estático y/o generando solo EPUB.

## 2. Flujo de procesamiento

```text
CLI ─► UniversalDomainCrawler.crawl()
          │  cola BFS (url, profundidad) ◄──────────────┐
          ▼                                             │
       robots.txt ─► Fetcher.render(url) ─► extract_content() ─► enlaces permitidos
                         │                       │
                         │                       └─► descarga de medios (callback)
                         ▼
                   crawl_state.json (tras cada página, escritura atómica)
          ▼
       build_epub() / build_pdf()
```

### 2.1 Normalización y alcance (`urls.py`)

- `normalize_url`: elimina el fragmento y los parámetros de seguimiento (`utm_*`,
  `fbclid`, `gclid`, `msclkid`, `_ga`…), pasa esquema y host a minúsculas, elimina el
  puerto por defecto, la barra final y `/index.html` (solo sin query). Es idempotente.
- `root_domain`: dominio registrable aproximado con una lista de sufijos compuestos
  (`co.uk`, `com.es`, `github.io`…). Las IP y `localhost` se tratan como dominio propio.
- `path_in_prefix`: `--prefix /docs` acepta `/docs` y `/docs/…`, nunca `/docsxyz`.
- Se descartan enlaces a ficheros binarios (`SKIP_EXTENSIONS`), `mailto:`, `tel:` y
  `javascript:`.

### 2.2 Motores de descarga (`fetchers.py`)

| | `BrowserFetcher` | `StaticFetcher` |
|---|---|---|
| Tecnología | Chromium headless (Playwright) | `urllib` (biblioteca estándar) |
| JavaScript / SPA | Sí | No |
| Bloqueo de red publicitaria | `page.route("**/*")` aborta dominios de `AD_DOMAINS` | n/a (no carga subrecursos) |
| Medios dinámicos | Escucha `response` y captura `audio/*` y `video/*` | No |
| Lazy-loading | Scroll incremental (hasta 15 000 px) | No |
| Requisitos | Chromium (`--install-browser`) | Ninguno |

`--engine auto` intenta abrir Chromium y, si falla (no instalado, librerías del sistema
ausentes), registra el motivo y usa el motor estático. Con `--engine browser` el fallo es
un error explícito. Ambos rechazan respuestas HTTP ≥ 400 y contenidos no HTML.

`install_browser()` invoca el driver incluido en el paquete `playwright`
(`compute_driver_executable()` + `install chromium`), por lo que funciona también dentro
de los ejecutables de PyInstaller sin Python instalado.

### 2.3 Filtrado de publicidad (`ad_filter.py`)

- **Capa 1 (red)**: `AdCleaner.is_ad_url` compara el **host** (dominio exacto o subdominio)
  con `AD_DOMAINS`, más reglas de ruta (`facebook.com/tr`) y prefijos (`adservice.google.*`).
  La versión original comparaba por subcadena y marcaba URLs legítimas.
- **Capa 2 (estructura)**: elimina `nav`, `footer`, `aside`, `header` (salvo el `header`
  de un `article`), `script`, `style`, `iframe`, `form`, `button`, `svg`, `canvas` y nodos
  ocultos (`hidden`, `aria-hidden="true"`, `display:none`, `visibility:hidden`).
- **Capa 3 (atributos)**: `AD_KEYWORDS_RE` sobre `id`, `class`, `role`, `aria-label`,
  `data-*`; protege `p/article/main/section` con más de 450 caracteres.
- **Capa 4 (texto y píxeles)**: rótulos cortos («Publicidad», «Sponsored»…) e imágenes
  ≤ 3 px.

### 2.4 Extracción (`extractor.py`)

`extract_content(html, page_url, download, is_allowed_link, sniffed_media)` devuelve
`ExtractedPage(title, blocks, links)`:

1. Recoge los enlaces **antes** de limpiar (los menús se eliminan después) y respeta `<base href>`.
2. Título: primer `<h1>` del contenido, si no `<title>`, si no la URL. El `<h1>` usado como
   título no se repite como bloque.
3. Contenedor: `<main>` › `<article>` › `<body>`.
4. Tipos de bloque:

| Tipo | Campos | Origen |
|---|---|---|
| `heading` | `level` (h1–h4; h5/h6 → h4), `text` | `h1`–`h6` |
| `text` | `tag` (`p`, `li`, `blockquote`, `dt`, `dd`), `text`, `depth` (listas) | |
| `code` | `text` (indentación conservada) | `pre` |
| `table` | `rows` (lista de filas) | `table` (ignora tablas anidadas) |
| `image` | `path`, `alt`, `url` | `img` (`src`, `data-src`, `data-lazy-src`, `data-original`, `srcset`, `<picture><source>`, `data:` URI) |
| `audio` / `video` | `path` (o `null`), `url` | etiquetas o tráfico capturado |

Las descargas se delegan en el callback `download(url, tipo)`, lo que permite probar la
extracción sin red.

### 2.5 Medios (`crawler.py`)

- Las imágenes se validan por **firma binaria** (PNG, JPEG, GIF, WebP, AVIF): se descartan
  páginas de error servidas como imagen y se corrige la extensión real. SVG se descarta
  (puede contener scripts).
- Audio/vídeo: extensión por `Content-Type` o URL; límite `--max-media-mb` (cabecera
  `Content-Length` y tamaño real).
- Nombre: `<nombre-saneado>_<sha256(url)[:12]><ext>` en `media/`. Las rutas se guardan
  **relativas** (`media/…`), así la carpeta de salida puede moverse.
- Las descargas fallidas se recuerdan durante la ejecución para no repetirlas.

### 2.6 Bucle de rastreo y persistencia

- BFS con límite de páginas con contenido (`-n`), de profundidad y de intentos
  (`10 × n`, evita bucles en sitios sin contenido).
- Redirecciones: se trabaja con la URL final; si la URL inicial redirige a otro host
  (`ejemplo.com` → `www.ejemplo.com`) el alcance se ajusta.
- Deduplicación por URL normalizada y por **hash del contenido** (páginas idénticas con
  distinta URL).
- `robots.txt` por origen, con caché; se omite con `--ignore-robots`.
- `crawl_state.json` (versión 2; en Android, versión 3 con las páginas en `pages.jsonl`, ver 7.4.1):

```json
{
  "version": 2,
  "start_url": "https://ejemplo.com/",
  "visited": ["…"],
  "queue": [["https://ejemplo.com/b", 1]],
  "downloaded_media": {"https://ejemplo.com/a.png": "media/a_1f2e3d4c5b6a.png"},
  "content_hashes": ["…"],
  "pages": [{"url": "…", "depth": 0, "title": "…", "blocks": [ … ]}]
}
```

  Se escribe de forma atómica (`tempfile` + `os.replace`) tras cada página. Guardar la
  **cola** corrige el fallo principal de la versión original: al reanudar, la URL inicial
  ya estaba visitada y no se añadía ninguna página nueva. Los estados de la versión 1 se
  migran (las páginas guardadas se vuelven a visitar para reconstruir la cola).
  Con más de 200 páginas el estado se guarda como mucho cada 15 s (si no, reescribir un
  JSON enorme tras cada página dominaría el tiempo); al terminar o cortar se guarda siempre.
- **Todo el dominio**: `max_pages <= 0` y `max_depth < 0` significan sin límite
  (`sys.maxsize`; en Kotlin `Int.MAX_VALUE`); el registro muestra `[n/∞]`. El ámbito sigue
  siendo el dominio de la URL inicial (más subdominios con `--subdomains`, más `--prefix`).
  CLI: `--todo-el-dominio`/`--whole-domain`. Android: casilla «Todo el dominio»
  (`maxPages = 0`, `maxDepth = -1`).
- **URLs pendientes**: `pending_urls(limit)` devuelve la cola en orden; `pending_urls.txt`
  (una URL por línea con su profundidad) se reescribe tras cada página y al terminar. En
  Android `CrawlProgress.pending` lleva las 300 primeras y `visited` el total, y
  `MainActivity` las muestra en el panel desplegable «URLs pendientes».
- Ctrl+C: la página en curso vuelve a la cola, se guarda el estado y se generan los libros
  con lo obtenido.

### 2.7 Encuadernación (`builders.py`)

- `escape_html` usa `html.escape(quote=True)` y elimina caracteres de control no válidos en
  XML (la versión original no escapaba la comilla simple y rompía atributos).
- **EPUB** (`build_epub`): un capítulo XHTML por página, imágenes en `images/` (solo
  formatos admitidos por EPUB: PNG, JPEG, GIF, WebP; nunca referencias rotas), CSS propio,
  `toc`, `ncx` y `nav`, identificador `urn:uuid` estable (título + URL inicial), metadatos
  `dc:date` y `dc:source`.
- **PDF** (`build_pdf`): HTML5 con `@page` A4, portada, índice con número de página
  (`target-counter`) y pie «Página X de Y». `base_url` es la URI de la carpeta de salida con
  barra final, para resolver `media/…`.

### 2.6.1 Índice de URLs (`url_index.py`, 1.7.2)

Con `order="index"` (por defecto) `crawl()` hace primero `_build_index()`: sitemaps
(`Sitemap:` de robots.txt, `/sitemap.xml`, `/sitemap_index.xml`, índices y `.xml.gz`) y un
recorrido en anchura con `StaticFetcher` que solo lee enlaces `<a href>` (tope: 5 × páginas,
mínimo 200; 100 000 sin límite), respetando alcance, robots y profundidad. `index_key` ordena
por host, segmentos de ruta con orden natural (`index.html` = su carpeta) y query; la URL
inicial va primero. La cola se reordena cada vez que se añaden enlaces y las páginas se
devuelven ordenadas por esa clave. `indice_urls.txt` y `index_built` (en el estado) permiten
reanudar sin repetir la fase 1.

### 2.7.0 Volúmenes (`volumes.py`, `Volumes.kt`; 1.7.2, por volumen desde 1.8.0)

`split_volumes` agrupa las páginas en orden, sin partir ninguna, hasta un tamaño estimado
(`--volume-mb`, 500 por defecto: imágenes admitidas en EPUB, contadas una vez por volumen,
más 2 bytes por carácter de texto y 6 KB por capítulo, ×1,15) y un máximo de capítulos
(`--volume-chapters`). El reparto se hace una vez, antes de encuadernar, y es el mismo para
EPUB, PDF y grafo, así que N se conoce desde el principio.

Desde 1.8.0 la generación va volumen a volumen (`cli._build_volumes`,
`ArchiveService.buildVolumes`): EPUB, PDF y grafo del volumen (`<base> - volumen X de N`
+ `.epub`, `.pdf`, `.grafo.html`, `.grafo.json`, `.graphml`, `.grafo.zip`); después, si el
archivado no se detuvo, se borran los ficheros de `media/` cuyo último uso
(`media_last_use`/`Volumes.mediaLastUse`) es ese volumen y se libera la memoria (escritorio:
bloques de las páginas y `gc.collect()`; Android: cachés de `PageStore` y
`MemoryGuard.release`, que vuelve a medir la RAM). Al terminar: escritorio borra `media/`,
`crawl_state.json` y `pending_urls.txt` (`remove_work_data`) si ningún volumen falló;
Android además **archiva por partes**: si el rastreo para por el espacio de trabajo
(`Crawler.storageFull`), `ArchiveService` encuaderna las páginas nuevas (desde
`paginas_encuadernadas` de `.volumenes.json`), borra `media/`, `.pdf_media/` y las copias de
IA, llama a `Crawler.continueAfterFreeing()` y vuelve a `crawl()`; los volúmenes ya hechos no
cuentan en el límite (`Crawler.finishedBytes` = `Volumes.outputBytes`). Mientras no se sabe
N los ficheros son `<base> - volumen X de` (`Volumes.partStem`, título `partTitle`); al
terminar sin detenerse `Volumes.finishNames` los renombra todos a `… de N`. Si todo cabe en
una parte, se nombran ya con N. Las copias en Descargas se hacen al final, con el nombre
definitivo. Al terminar, Android borra `media/` y `.pdf_media/`, conserva `crawl_state.json` y `pages.jsonl` para
«Leer con IA» y deja la marca `.trabajo_liberado`: el siguiente archivado de esa web empieza
de cero. `--conservar-trabajo` (GUI/TUI: «Liberar espacio») desactiva el borrado en
escritorio. Al empezar se borran los volúmenes (y fascículos `_fasciculo_NN` de versiones
anteriores) de ejecuciones anteriores de los formatos que se generan (`stale_volume_files`).

### 2.7.1 Grafo de conocimiento (`graph.py`, 1.7.0)

- Nodos: `page` (una por página), `section` (encabezados h1-h3, máx. 15 por página),
  `concept` (frases clave por TF-IDF: bigramas, trigramas «X de Y» y nombres propios;
  se descartan las palabras vacías iniciales y los subtérminos absorbidos por una frase
  más larga; máx. 80 globales y 10 por página) y `media` (imagen/audio/vídeo, una sola
  vez aunque se repita; ruta `media/…` o URL).
- Aristas: `links` (enlaces internos entre páginas archivadas), `contains`, `mentions`
  (peso = frecuencia), `includes`, `related` (conceptos que coinciden en ≥2 páginas) y,
  en Android con IA, `relation` (tripletas sujeto-relación-objeto de
  `llm/GraphExtractor.kt`).
- Salidas: `.grafo.html` (plantilla `src/grafo_viewer.html` con los datos incrustados;
  canvas con disposición por fuerzas), `.grafo.json` (`format: web-book-archiver-graph/1`),
  `.graphml` y `.grafo.zip` (todo + `media/`, sin recomprimir).
- Android usa la misma plantilla (`core/GraphViewer.kt`, generada desde el HTML; el test
  `tests/test_graph.py` comprueba que son idénticas) y `core/Graph.kt` reproduce la misma
  lógica (`GraphTest` usa los mismos datos que el test de Python).

### 2.8 CLI (`cli.py`)

Códigos de salida: `0` correcto, `1` error, `2` sin contenido, `64` uso incorrecto.
`--rebuild` regenera los libros desde `crawl_state.json` sin red.

### 2.9 Interfaces gráfica y de terminal (`gui.py`, `tui.py`, `runner.py`, 1.7.1)

- `main.py` decide la interfaz: con argumentos, la CLI (`--gui` y `--tui` abren las otras);
  `web-book-archiver-gui.exe` (Windows, sin consola) siempre abre la ventana; sin argumentos,
  si el `.exe` de consola se abrió con doble clic (`GetConsoleProcessList` ≤ 1, o ≤ 2 en el
  `.exe` único) se oculta la consola (`FreeConsole`) y se abre la ventana; en Linux, sin
  terminal (`stdin` no es tty) y con `DISPLAY`/`WAYLAND_DISPLAY`, también la ventana.
- `gui.py` (Tkinter/ttk) y `tui.py` (Textual) solo arman las opciones (`runner.Options`) y
  lanzan la propia CLI en **otro proceso** (`runner.CliRun`: `web-book-archiver.exe` junto al
  lanzador, el mismo ejecutable en Linux y en el `.exe` único, `python -m src` desde el
  código). La salida se lee línea a línea; en Windows con `CREATE_NO_WINDOW`.
- **Detener**: la CLI acepta `--stop-file` (oculta); el rastreador mira si existe antes de
  cada página, marca `interrupted`, guarda el estado y encuaderna lo obtenido, como con
  Ctrl+C. Una segunda pulsación mata el proceso.
- Salida por sitio: `<carpeta base>/<dominio>` (`runner.output_dir_for`), por defecto en
  `Documentos/Web Book Archiver`.

## 3. Pruebas

```bash
pip install -r requirements-dev.txt
python -m pytest -q
```

| Fichero | Cubre |
|---|---|
| `test_urls.py` | normalización, dominio raíz, prefijos, nombres de fichero |
| `test_ad_filter.py` | hosts publicitarios, limpieza estructural, falsos positivos |
| `test_extractor.py` | bloques, título, código, enlaces, `base`, srcset/picture, data URI, medios |
| `test_builders.py` | escape, XHTML válido, estructura EPUB, rutas antiguas, PDF |
| `test_crawler.py` | rastreo real contra servidor local, prefijo, profundidad, reanudación, estado v1 y corrupto, robots.txt, redirecciones, validación de imágenes, límite de tamaño |
| `test_cli.py` | versión, errores de uso, extremo a extremo, `--rebuild` |
| `test_browser.py` | SPA renderizada con Chromium (se omite si no hay navegador) |

Variable `WBA_BROWSER_PATH`: Chromium alternativo para las pruebas y la CLI.

## 4. Distribución

### 4.1 Paquetes generados

| Paquete | Cómo se construye | Probado en |
|---|---|---|
| `web-book-archiver-src.zip` | `git archive` | — |
| `web-book-archiver_1.7.3_amd64.deb` | `packaging/linux/build_linux.sh` (PyInstaller + `dpkg-deb`) | Ubuntu 24.04 limpio: instalar, generar EPUB/PDF, desinstalar |
| `web-book-archiver-1.7.3-x86_64.AppImage` | ídem (`appimagetool` + runtime type2) | Debian 12 mínimo (sin fuentes) |
| `web-book-archiver-1.7.3-linux-x86_64.run` | ídem (`makeself`) | Fedora 40, usuario sin privilegios; desinstalación |
| `web-book-archiver-1.7.3-linux-x86_64.tar.gz` | ídem | — |
| `web-book-archiver-1.7.3-win64.exe` (un solo fichero) | PyInstaller bajo Wine (`packaging/windows/build_windows_wine.sh`) | Wine 9 |
| `web-book-archiver-1.7.3-win64.msi` | `wixl` (msitools) sobre la carpeta de PyInstaller | Wine: instalación silenciosa, uso y desinstalación |
| `web-book-archiver-1.7.3-win64-portable.zip` | carpeta de PyInstaller | Wine |

Los binarios Linux se compilan en Ubuntu 22.04, por lo que requieren **glibc ≥ 2.35**.
Incluyen Python, todas las librerías, Pango/HarfBuzz/fontconfig y fuentes DejaVu
(`runtime_env.configure_fonts` genera un `fonts.conf` que añade las fuentes incluidas a
las del sistema: sin ello WeasyPrint fallaba en sistemas sin fuentes).

Los binarios Windows incluyen las DLL de GTK 3.24.31 (Pango, HarfBuzz, fontconfig) del
*GTK for Windows Runtime Environment Installer*, recogidas por el hook de PyInstaller de
WeasyPrint.

**Navegador del sistema y carpeta de Chromium (1.7.2)**: dentro de PyInstaller,
Playwright pone `PLAYWRIGHT_BROWSERS_PATH=0` (navegadores dentro del paquete); en el `.exe`
único esa carpeta es temporal (`_MEIxxxx`) y Chromium «desaparecía».
`runtime_env.configure_browsers()` fija la carpeta estándar antes de cargar Playwright. Si
falta el Chromium de Playwright, `BrowserFetcher` lanza Edge, Chrome, Chromium o Brave del
sistema (`fetchers.find_system_browser`) con `executable_path`. Si tampoco hay, o con
`--engine firefox`, `FirefoxFetcher` usa el Firefox instalado con Selenium (Playwright solo
admite su Firefox parcheado) con el geckodriver incluido en el paquete
(`tools/fetch_geckodriver.sh` lo deja en `packaging/geckodriver/` antes de PyInstaller; el CI
exige que esté con `WBA_REQUIRE_GECKODRIVER=1`); desde el código fuente, Selenium Manager lo
descarga a `~/.cache/selenium`;
los medios se bajan con urllib y la publicidad se filtra en el HTML.

**Chromium no se incluye** (≈ 150 MB por plataforma, y Playwright exige que coincida con su
versión): se descarga una vez con `--install-browser` en `~/.cache/ms-playwright` o
`%LOCALAPPDATA%\ms-playwright`. Sin él, el modo `auto` usa el motor estático.

**MSI**: `wixl` no admite `<Environment>`, así que el instalador no modifica el `PATH`
global. Registra el programa en `App Paths` y crea en el menú Inicio «Web Book Archiver»
(`web-book-archiver-gui.exe`, también en el escritorio), «Web Book Archiver (terminal)»
(`--tui`) y «Web Book Archiver (consola)», que abre `cmd` con la carpeta de instalación en
el `PATH`.

**GUI y TUI en los paquetes**: el spec de PyInstaller incluye `tkinter` (Tcl/Tk) y
`textual`; en Windows la carpeta lleva dos ejecutables (`web-book-archiver.exe` de consola y
`web-book-archiver-gui.exe` sin consola). En Linux hace falta `python3-tk` al compilar
(`build_linux.sh` comprueba que `libtk8.6` y `textual` estén dentro) y los paquetes
instalan dos lanzadores: `web-book-archiver.desktop` (ventana, con la acción «Interfaz de
terminal») y `web-book-archiver-tui.desktop` (`Terminal=true`).

### 4.2 Reconstruir los paquetes

```bash
# Linux (requiere docker, appimagetool y runtime-x86_64 de AppImage)
APPIMAGETOOL=/ruta/appimagetool APPIMAGE_RUNTIME=/ruta/runtime-x86_64 \
  packaging/linux/build_linux_docker.sh dist-packages

# Windows desde Linux (docker tobix/pywine + msitools + runtime GTK extraído)
packaging/windows/build_windows_wine.sh /ruta/gtk-runtime dist-windows
```

O, más sencillo, subir el repositorio a GitHub: `.github/workflows/build.yml` ejecuta las
pruebas (con Chromium real), compila en Linux y en **Windows reales**, prueba los
binarios, genera el MSI y, al crear una etiqueta `v1.6.0`, publica todo en una Release.

### 4.3 Android (APK)

Hay una app nativa en Kotlin, `web-book-archiver-1.7.3-android.apk`. No reutiliza el
código Python: es una traducción a Kotlin del mismo diseño. Arquitectura, compilación y
pruebas en el apartado 7.

## 5. Puntos de extensión

- **Reglas de limpieza**: `AD_DOMAINS`, `AD_KEYWORDS_RE`, `AD_TEXT_LABELS_RE` en
  `src/ad_filter.py`.
- **Nuevo motor**: cualquier clase con `render(url) -> RenderResult`,
  `fetch_bytes(url, max_bytes) -> BytesResult`, `fetch_text(url)`, `name` y protocolo de
  contexto, devuelta por `UniversalDomainCrawler._open_fetcher`.
- **Autenticación / cookies**: en `BrowserFetcher.__enter__`, pasar
  `storage_state="auth.json"` a `browser.new_context(...)`.
- **Nuevos formatos de salida**: consumen la lista `pages` (o `crawl_state.json`); ver
  `build_epub`/`build_pdf`.
- **Procesamiento multimedia** (p. ej. transcripción con Whisper): los bloques `audio` y
  `video` de `crawl_state.json` contienen la ruta local relativa a la carpeta de salida.

## 6. Cambios respecto al código original del dossier

| Problema en el original | Corrección |
|---|---|
| Reanudar no añadía páginas (la URL inicial ya estaba en `visited` y la cola no se guardaba) | Cola persistida; migración de estados v1 |
| `crawl_state.json` podía quedar corrupto al interrumpir | Escritura atómica; Ctrl+C guarda y genera libros parciales |
| `is_ad_url` por subcadena (falsos positivos) | Comparación por host |
| Atributos HTML con comilla simple sin escapar | `html.escape(quote=True)` y XHTML validado en pruebas |
| `<pre>` perdía la indentación | Texto original conservado |
| Listas anidadas duplicaban texto; `<h1>` duplicado con el título | Texto propio por `<li>` con `depth`; se omite el `<h1>` del título |
| `/` y `/index.html` como páginas distintas; páginas idénticas repetidas | Normalización y hash de contenido |
| Imágenes no validadas (páginas de error HTML, tipo `image/bin` en el EPUB) | Firma binaria y tipos EPUB válidos; sin referencias rotas |
| Rutas absolutas de medios en el estado | Rutas relativas (compatibles con las antiguas) |
| `--prefix /guia` aceptaba `/guiaxyz` | Coincidencia por segmentos |
| Dominio raíz incorrecto en `co.uk`, IPs, puertos | `root_domain` con sufijos compuestos |
| `weasyprint` se importaba siempre (sin Pango no arrancaba ni para EPUB) | Importación diferida |
| Sin Chromium la herramienta no funcionaba | Motor estático y modo `auto`; `--install-browser`, `--browser-path` |
| No respetaba `robots.txt` | Respetado por defecto |
| `document.body` nulo o respuestas no HTML abortaban la página | Scroll protegido; control de estado HTTP y tipo de contenido |
| Parámetros sin validar | Validación de números y URL (se añade `https://` si falta) |

## 7. App Android (`android/`)

### 7.1 Por qué una traducción y no Python empaquetado

Playwright no tiene Chromium para Android y WeasyPrint depende de Pango/HarfBuzz
nativos. La app sustituye cada pieza por su equivalente de la plataforma:

| Escritorio (Python) | Android (Kotlin) |
|---|---|
| `BrowserFetcher` (Playwright/Chromium) | `WebViewFetcher`: WebView invisible del sistema (Chromium) |
| `StaticFetcher` (urllib) | `StaticFetcher` (HttpURLConnection) |
| `AdCleaner` (BeautifulSoup) | `AdCleaner` (Jsoup), mismas reglas |
| `extractor.py` | `Extractor.kt`, mismos bloques |
| `urls.py`, `crawler.py` | `Urls.kt`, `Crawler.kt`, `RobotsTxt`, `Media.kt` |
| ebooklib | `Books.buildEpub`: EPUB 3 + NCX escrito a mano con `java.util.zip` |
| WeasyPrint | `PdfExporter`: `WebView.createPrintDocumentAdapter` → PDF |
| CLI | `MainActivity` (formulario) + `ArchiveService` (servicio en primer plano) |

### 7.2 Estructura

```text
android/
├── settings.gradle.kts, build.gradle.kts, gradle.properties (versión)
├── core/                       # Kotlin/JVM puro, sin Android: se prueba en el ordenador
│   ├── src/main/kotlin/com/webbookarchiver/core/
│   │   ├── Urls.kt             # normalización, urljoin (RFC 3986), alcance, nombres
│   │   ├── AdCleaner.kt        # filtro de publicidad/ruido
│   │   ├── Extractor.kt        # HTML -> bloques
│   │   ├── Fetchers.kt         # interfaz Fetcher + StaticFetcher
│   │   ├── Robots.kt           # robots.txt (RFC 9309: comodines, regla más larga)
│   │   ├── Media.kt            # firmas de imagen, extensiones, data: URI
│   │   ├── Crawler.kt          # BFS, deduplicación, estado JSON v2 y reanudación, cancelación
│   │   ├── Model.kt            # Block, Page
│   │   └── Books.kt            # HTML de capítulo, EPUB, HTML del PDF
│   └── src/test/…              # 38 pruebas JUnit 5 (traducción de las de pytest + EPUBCheck)
├── app/
│   ├── src/main/AndroidManifest.xml, res/ (icono, tema claro/oscuro, red)
│   ├── src/main/kotlin/com/webbookarchiver/app/
│   │   ├── MainActivity.kt     # interfaz (vistas creadas en código, sin AndroidX)
│   │   ├── ArchiveService.kt   # servicio en primer plano (dataSync), notificación, wake lock
│   │   ├── ArchiveJob.kt       # estado compartido servicio <-> pantalla
│   │   ├── WebViewFetcher.kt   # motor navegador
│   │   ├── PdfExporter.kt      # HTML -> PDF con el motor de impresión
│   │   ├── Downloads.kt        # copia a Descargas/WebBookArchiver (MediaStore, Android 10+)
│   │   └── ArchiveFileProvider.kt # proveedor de solo lectura para Abrir/Compartir
│   ├── src/main/kotlin/android/print/PdfPrinter.kt
│   ├── src/test/…              # pruebas de humo con Robolectric (ver 7.5)
│   └── proguard-rules.pro      # reglas de R8
└── tools/
    ├── build_apk.sh            # compilación completa del APK
    ├── check_api_level.py      # sustituto de la regla NewApi de Lint
    └── api-allowlist.txt       # usos de API > minSdk revisados
```

Sin dependencias de AndroidX: solo el framework, `kotlin-stdlib` y `jsoup`. `org.json`
lo aporta Android (en el ordenador solo se usa para compilar y probar).

### 7.3 Detalles del motor navegador

- Un único WebView creado en el hilo principal, sin mostrar, maquetado a 1280×2000 px.
  El hilo del rastreo espera con latches mientras el WebView trabaja.
- Espera: evento `onPageFinished` (límite = timeout), luego «red en calma» (1 s sin
  peticiones, máximo 7 s), luego scroll progresivo por JavaScript para el lazy-loading,
  y por último lee `document.documentElement.outerHTML` con `evaluateJavascript`
  (no se usa `addJavascriptInterface`, para no exponer nada a las webs).
- `shouldInterceptRequest` bloquea las peticiones a `AdCleaner.AD_DOMAINS` y apunta las
  URL de audio/vídeo (sustituye a la escucha de respuestas de Playwright, por extensión).
- Errores HTTP del documento principal (`onReceivedHttpError`), descargas no HTML
  (`DownloadListener`) y errores de red/TLS se devuelven como en Playwright.
- Medios y robots.txt se descargan por HTTP directo con las cookies y el agente de
  usuario del WebView.

### 7.4 PDF

`PdfPrinter` (en el paquete `android.print`, porque los constructores de
`LayoutResultCallback`/`WriteResultCallback` solo son visibles en ese paquete; es la
técnica habitual de las bibliotecas HTML→PDF) llama a `onLayout`/`onWrite` del
adaptador de impresión del WebView con A4 a 600 ppp. El HTML se escribe junto a `media/`
y se carga como `file://` con la red bloqueada. Chromium respeta los `break-*` del CSS;
no admite los contadores de página de WeasyPrint, por eso no hay «Página X de Y».

### 7.4.1 Memoria y archivos grandes (1.7.4)

Antes todo el libro vivía en memoria y la app se cerraba (OutOfMemoryError o cierre del
proceso de Chromium) con webs grandes. Desde la 1.7.4:

- **Reserva de trabajo y presupuesto** (`MemoryBudget`, `MemoryGuard.configure`, 1.8.0):
  al empezar cada archivado se mide la RAM libre del sistema
  (`ActivityManager.MemoryInfo.availMem`). Reserva = mín(3 GB, ½ de la RAM libre; ¼ en
  móviles con poca RAM; ⅛ si `lowMemory`), mínimo 64 MB. Presupuesto del contenido en el
  montón = mín(reserva, ⅓ del montón libre), mínimo 16 MB. `MemoryBudget.pdfVolume` fija el
  tamaño de los volúmenes PDF según la reserva (≥2 GB: 300 MB/500 capítulos; ≥1 GB:
  150/300; ≥512 MB: 100/200; si no, 60/120). `MemoryGuard.release` la vuelve a medir entre
  volúmenes y la baja si el sistema va más justo. El registro lo muestra.
- **Páginas en disco** (`PageStore`, `pages.jsonl`): cada página se escribe en cuanto se
  extrae (una línea JSON); en memoria solo hay los desplazamientos y una caché LRU dentro
  del presupuesto, que se vacía con `onTrimMemory`. Es una `List<Page>`: los fascículos son
  `subList()` y se leen del disco al encuadernar.
- `crawl_state.json` **versión 3**: sin páginas dentro (`pages_file`, `pages_count`), se
  escribe por partes y se lee con `JsonStream` (lector por partes). Los estados v1/v2 se
  migran a `pages.jsonl` al reanudar. Al reanudar se descartan las páginas posteriores al
  último guardado.
- **Medios** directos a disco (`Fetcher.fetchToFile`): un vídeo de 200 MB ya no pasa por
  memoria; el tipo se detecta con los primeros bytes.
- **EPUB** (capítulos e imágenes a trozos), **HTML del PDF** (`writePdfHtml`) y **.zip del
  grafo** se escriben por partes.
- **PDF**: volúmenes del tamaño que marca `MemoryBudget.pdfVolume`; las imágenes de más
  de 1600 px o 1,5 MB se sustituyen por copias reducidas (`.pdf_media/`, decodificadas con
  `inSampleSize`).
- **Visión**: las imágenes se reducen a 1024 px antes de pasarlas a LiteRT-LM.
- **WebView**: `onRenderProcessGone` en el motor navegador, el PDF, el grafo y el
  navegador de inicio de sesión: si Chromium se queda sin memoria se pierde esa página o
  pantalla, no la app.
- **Lectura con IA**: el índice de búsqueda solo incluye los capítulos que caben en el
  presupuesto.
- **Almacenamiento (1.7.5)**: `JobRequest.storageLimitMb` (5120 MB) limita la carpeta de
  cada web. `CrawlOptions.maxStorageMb` × `crawlStorageShare` (0,5) es el tope del rastreo:
  se mide la carpeta al empezar (`Storage.dirSize`) y se suma cada página y medio; al
  pasarlo el rastreo hace una pausa (`Crawler.storageFull`), se encuaderna lo guardado, se
  libera y sigue (archivado por partes); con menos de `minFreeDiskMb` (300) libres en el
  disco para del todo. Cada volumen se estima antes
  (`Volumes.estimatePageBytes`) y se omite si no cabe; el grafo va sin `media/` si no cabe.
  Desde 1.8.0, antes de empezar `MainActivity.checkStorageThenStart` comprueba el disco
  con `Storage.reducedLimitMb`: si no caben los 5 GB más el margen de seguridad
  (`Storage.safetyMargin`: máx(1 GB, 10 % del disco)), ofrece usar lo posible (libre +
  carpeta − margen, mínimo 512 MB) con volúmenes de como mucho ⅙ de ese espacio
  (`Storage.volumeMbFor`). El servicio no empieza si el disco no tiene `storageLimitMb`
  (sin contar los libros ya hechos).

### 7.5 Compilar

El entorno donde se creó no tiene acceso al Maven de Google, así que el APK **no usa el
Android Gradle Plugin**: Gradle compila el Kotlin contra `android.jar` y las
herramientas del SDK hacen el resto.

```bash
# Requisitos: JDK 17+, Gradle 8.x, SDK con platforms;android-35 y build-tools;35.0.1
export ANDROID_HOME=/ruta/al/sdk
# Firma de publicación (si no se define, se crea una clave de pruebas)
export WBA_KEYSTORE=/ruta/wba-release.keystore WBA_KEYSTORE_PASS=… WBA_KEY_ALIAS=wba
android/tools/build_native.sh   # llama.cpp para arm64-v8a y x86_64 (ver android/native/README.md)
android/tools/build_apk.sh      # -> android/build/apk/web-book-archiver-1.2.0-android.apk
```

Pasos: pruebas de `:core` → `:app:jar` → `aapt2 compile/link` (minSdk 26, targetSdk 35)
→ R8 (`--release`, reglas en `proguard-rules.pro`, que conservan los nombres que usa el JNI)
→ comprobación de niveles de API
(`check_api_level.py` contra `api-versions.xml`; falla si aparece un uso nuevo que no
esté en `api-allowlist.txt`) → bibliotecas nativas en `lib/<abi>/` → `zipalign` →
`apksigner` (v2+v3) → `apksigner verify`.

La clave de firma del APK publicado **no está en el repositorio**. Hay que guardarla:
sin ella no se pueden publicar actualizaciones que se instalen encima.

Abrirlo en Android Studio: el proyecto Gradle se importa, pero para ejecutar desde el IDE
habría que añadir el plugin `com.android.application` al módulo `app` (no se pudo
verificar aquí por falta de acceso al Maven de Google).

### 7.6 Pruebas

| Qué | Cómo | Resultado |
|---|---|---|
| Lógica (`:core`) | `gradle :core:test` (JUnit 5) contra el mismo sitio de prueba que pytest (`tests/fixtures/site`) servido en local | 38/38 |
| EPUB | EPUBCheck 5.2.1 dentro de las pruebas | sin errores ni avisos |
| APIs por encima de minSdk | `check_api_level.py` sobre el dex final | 2 usos, ambos protegidos con `SDK_INT >= 29` |
| Firma y manifiesto | `apksigner verify`, `aapt2 dump badging/permissions` | correcto |
| Interfaz y servicio | `gradle :app:test` (Robolectric 4.14, Android 14 simulado) | escritas; **no ejecutadas** aquí: Maven Central rechazó (HTTP 429) la descarga del Android simulado |
| Motor WebView y PDF | solo en dispositivo o emulador | **pendiente**: el entorno no tiene KVM para un emulador |

Prueba manual recomendada en un móvil: archivar `https://example.com` con cada motor,
una web con JavaScript (motor navegador), detener y reanudar, y abrir EPUB y PDF.

### 7.7 IA: motor local, enrutador y API (1.2.0)

Paquete `com.webbookarchiver.core.llm` (JVM puro, probado en el ordenador) y, en la app,
`AiConfig`, `AiEngine`, `AiService` y `AiActivity`.

| Pieza | Qué hace |
|---|---|
| `native/wbllama_jni.cpp` + `LlamaNative` | Puente JNI con llama.cpp (commit fijado en `build_native.sh`). Texto en UTF-8 como `byte[]`; plantilla de chat del propio GGUF; muestreo top-k → penalización → top-p → min-p → temperatura (greedy si temperatura 0). Solo CPU (`n_gpu_layers = 0`). |
| `LocalModel` / `LazyLocalModel` | Carga el GGUF bajo demanda, streaming con decodificador UTF-8 incremental, secuencias de parada, cancelación. Un solo hilo de generación a la vez. |
| `Providers` | Catálogo de 12 proveedores con plan gratuito y API compatible con OpenAI, con sus modelos ordenados por capacidad (semilla tomada de FreeLLMAPI, MIT © Tashfeen Ahmed). |
| `OpenAiClient` | `/chat/completions` con y sin SSE (`stream_options.include_usage`) y `/models`. |
| `Router` | Reescritura en Kotlin de la lógica de FreeLLMAPI: `auto` recorre la cadena; 401/403 descarta la clave, 429 pausa ese modelo lo que diga `Retry-After` (60 s por defecto), 5xx/red 15 s; si un proveedor falla antes de enviar texto se prueba el siguiente (después ya no: el texto enviado no se puede deshacer). El modelo local va al final o al principio (`preferLocal`). |
| `ApiServer` | HTTP/1.1 mínimo sobre `ServerSocket` (sin dependencias): `/health`, `/v1/models`, `/v1/chat/completions` (JSON o SSE con `[DONE]`), CORS, errores en formato OpenAI, token `Bearer` comparado en tiempo constante. Solo `127.0.0.1` salvo modo red. |
| `ModelDownloader` / `ModelCatalog` | Descarga reanudable (`Range`, reintentos, redirecciones) a `.part`, comprobación de tamaño y SHA-256 (valores de la API de Hugging Face) y de la cabecera `GGUF`. |
| `Summarizer` | Paso opcional del archivado: resumen de 2-4 frases por capítulo como bloque `blockquote` bajo un `h4` «Resumen (IA)». |
| `AiConfig` | Ajustes; claves de proveedores y token cifrados con AES-256-GCM (clave en el Android Keystore). |
| `AiService` | Servicio en primer plano: `specialUse` para el servidor (sin límite de tiempo, Android 14+), `dataSync` para descargas. |

Empaquetado nativo: `GGML_BACKEND_DL` + `GGML_CPU_ALL_VARIANTS` generan una biblioteca
por microarquitectura (7 en arm64, 15 en x86_64) y llama.cpp carga la mejor con
`ggml_backend_load_all_from_path(nativeLibraryDir)`; por eso el manifiesto lleva
`extractNativeLibs="true"`. Alineación de 16 KB activada (requisito de Android 15+).

Pruebas (`gradle :core:test`, ver `android/native/README.md`):

| Qué | Resultado |
|---|---|
| Motor local con llama.cpp real y un modelo diminuto (plantilla, generación, parada, carga bajo demanda) | OK en el ordenador (x86_64) |
| Enrutador contra un servidor OpenAI falso: failover, 429 + `Retry-After`, clave inválida, streaming, reserva local, modelo explícito, sin rutas | 6/6 |
| Servidor API: auth, `/v1/models`, JSON, SSE, reserva local, 400/404 | 2/2 |
| Descarga: redirección, reanudación tras corte, SHA-256 incorrecto | 5/5 |

**1.6.0 · Sin huecos en el PDF por iconos y galerías (escritorio y Android, versión única).**

- Caso real: rsnstitchbank.org (7 páginas) daba un PDF de 2037 páginas. Cada icono de lista
  (PNG de 1000×1000 blanco sobre transparente) se pintaba como figura a página casi entera y
  en blanco. Con las mismas páginas, `use` + `wall` pasan de 1012 a 41 páginas.
- `AdCleaner`: quita `<i>`/`<span>` de fuentes de iconos (`material-icons`, `material-symbols`,
  `fa-*`, `bi-*`, `glyphicon`, `*-icon`...) cuyo texto es una ligadura (`navigate_next`).
- `extractor` / `Extractor.kt`, papel de cada imagen (`_image_role` / `imageRole`):
  *icon* (clase icon/sideicon/favicon/emoji/avatar/bullet, ancho o alto ≤ 24 o imagen dentro
  de un enlace con texto en `li`/`nav`/`td`) se descarta; *thumb* (imagen dentro de un enlace
  con texto: tarjetas) se guarda con `thumb: true` y el texto del enlace como pie, y se quitan
  los bloques de texto de esa misma tarjeta; el resto es imagen normal.
- Al encuadernar, las miniaturas seguidas van en `<div class="gallery">` (5 por fila en PDF,
  3 en EPUB) con fondo gris claro para que se vean los iconos blancos. Cada capítulo del PDF
  empieza en página nueva; altura máxima de imagen normal 120 mm.
- Escritorio y Android comparten número de versión desde la 1.6.0.

**1.5.0 · Limpieza del texto y mejor comprensión (escritorio y Android).**

- `src/text_clean.py` y `core/TextClean.kt` (misma lógica en los dos): quitan caracteres
  invisibles (guion blando, espacio de ancho cero, BOM, marcas de dirección), convierten
  espacios duros/finos en espacios normales, juntan espacios repetidos y quitan el espacio
  antes de `, . ; : ! ? ) » …` y después de `( ¿ ¡ «` (sin tocar `.NET` o `1 .5`).
- El texto de cada elemento se saca recorriendo el DOM: las etiquetas en línea ya no meten
  espacios (`<b>hola</b>.` → «hola.»), un `<br>` es un espacio y dos seguidos separan
  párrafos.
- Texto suelto en `<div>`/`<section>` (sin `<p>`) se envuelve en párrafos en su sitio
  (`wrap_loose_text`), salvo que sea casi todo enlaces (menús, migas de pan) o muy corto.
- `tidy_blocks` / `TextClean.tidy` quita párrafos vacíos o de solo signos, duplicados
  seguidos, filas y columnas vacías de tablas, títulos colgando al final y líneas en blanco
  repetidas en el código. Se aplica al extraer y otra vez al encuadernar, así que también
  arregla libros de rastreos anteriores al regenerarlos.
- CSS del EPUB y del PDF con márgenes de párrafo, títulos, citas y listas más ajustados.
- IA (`Summarizer.pageText`): texto con `#` para títulos, `-` para listas, `>` para citas,
  tablas fila a fila y `[Imagen: alt]`; se salta el «Resumen (IA)» ya insertado y corta en
  fin de párrafo o de frase. `Reader` trocea por párrafos y antepone a cada fragmento su
  sección; la búsqueda BM25 usa una raíz aproximada (singular/plural, género).

**1.4.0 · FreeLLMAPI predeterminada para lectura y comprensión.**

- `Routing.kt`: estrategias `auto:smart` (predeterminada), `auto:balanced`, `auto:fast`,
  `auto:reliable` y orden manual, con los pesos de `scoring.ts` de FreeLLMAPI
  (fiabilidad / velocidad / inteligencia = 0,35/0,10/0,55 en *smart*). Inteligencia =
  nivel·1000 − √rango·31 (como FreeLLMAPI) + 150 si el modelo razona, normalizada min-max
  en la cadena; velocidad desde `speedRank`; fiabilidad = media Beta(1+éxitos, 1+fallos)
  por modelo, medida en la sesión. Perfil `auto:lectura` = *smart* + modelos con menos de
  32 k de contexto al final. Nombre `auto:<desconocido>` → `IllegalArgumentException` → 400.
- Catálogo con `Tier`, `speedRank` y `thinking` (valores de la semilla de FreeLLMAPI) y
  proveedor `freellmapi` cuya URL pone el usuario (su propio servidor), modelo `auto:smart`.
- `Reasoning`: quita `<think>…</think>` del texto final y en streaming (etiquetas partidas
  entre trozos); `OpenAiClient` ignora las partes `thinking` del contenido en lista (Magistral).
- `Reader`: troceo por capítulo (~1200 caracteres), búsqueda BM25 sin acentos ni palabras
  vacías, respuesta con citas `[Capítulo N]`, resumen del libro (reutiliza los resúmenes
  «Resumen (IA)») y explicación de capítulo. `ReaderActivity` en la app.
- `ChatRequest.localThinking = false` añade `/no_think` para Qwen3 local (resúmenes rápidos).
- Pruebas nuevas: orden por razonamiento, otras estrategias y perfil, fiabilidad, orden manual,
  servidor FreeLLMAPI propio, 400 y `X-Routed-Via`, partes de contenido, filtro de
  razonamiento, búsqueda y preguntas sobre el libro. Total `:core`: 69/69.
| En un móvil real (rendimiento, memoria, servicio, pantalla) | **pendiente**: no hay emulador ni dispositivo en el entorno de compilación |


### 7.8 Motor LiteRT-LM, visión y razonamiento (1.7.0)

- **Motores locales**: `app/LocalEngine.kt` elige según la extensión del modelo activo:
  `.gguf` → llama.cpp (CPU, `LazyLocalModel`); `.litertlm` → LiteRT-LM (`app/LiteRtModel.kt`).
  `LiteRtModel.load` prueba los aceleradores en orden (auto: NPU si el archivo es para la NPU
  de este chip, si no GPU; siempre CPU como reserva). La visión va en la GPU.
- **Biblioteca**: `android/vendor/litertlm/` (litertlm-android 0.20.1, litert 2.4.1; Apache
  2.0) traída del Maven de Google por el workflow `vendor-litertlm` (rama `vendor/litertlm`).
  `tools/extract_vendor.sh` saca `classes.jar` (con `tools/retarget_jar.py`: LiteRT-LM viene
  compilado para Java 25 y R8 8.6 solo lee hasta Java 21) y las `.so` arm64-v8a. El módulo
  `:app` compila con `-Xskip-metadata-version-check` (metadatos Kotlin 2.4). Manifiesto:
  `uses-native-library` de OpenCL (opcional). R8: `-keep com.google.ai.edge.**`.
- **Catálogo** (`core/llm/Models.kt`): `ModelEntry.engine`, `vision`, `npuChip`;
  `ModelCatalog.recommended(chip, ram)` y `forDevice(chip)` (los de NPU solo en su chip, con
  `Build.SOC_MODEL`). Predeterminado `gemma4-e4b` (variante `-gpu`).
- **Visión**: `ChatMessage.images` (rutas). `ChatRequest.fromJson` convierte `image_url`
  `data:` en archivos temporales. El enrutador pone primero el modelo local si la petición
  lleva imágenes y `LocalModelProvider.supportsVision()`; a la nube solo va el texto.
  `Summarizer(siteDir, vision)` adjunta hasta 2 imágenes ≥ 6 KB por capítulo;
  `ImageDescriber` rellena `Block.alt` (máx. 40 imágenes, modelo "local").
- **Razonamiento**: `Reasoning.split` separa `<think>…</think>` y `<|channel>…<channel|>`
  (Gemma 4); en LiteRT-LM el canal `thought` llega aparte (`ChatResult.reasoning`).
  `ChatRequest.thinkingBudget` → `ThinkingConfig`. `Reader` piensa con tope de 1024 tokens y,
  si la respuesta queda vacía, repite sin pensar. Resúmenes y relaciones del grafo, sin pensar
  (velocidad).

### 7.9 Avatar al estilo de Muse (1.9.0)

Muse (Meta) convierte cualquier imagen en un personaje que habla con la voz de la respuesta
(modelo de difusión en sus servidores, sin API). Aquí se replica el mecanismo en local y ligero:

- **Núcleo** (`core/avatar/`, sin Android): `Avatar.kt` (`AvatarSpec`, `Box` normalizado 0..1,
  `FaceGeometry` para completar y corregir ojos/boca), `FaceLocator.kt` (Gemma 4 con visión
  devuelve JSON `tipo/cara/ojo_izq/ojo_der/boca` en `[ymin,xmin,ymax,xmax]` 0..1000; también
  acepta 0..1 y `{x,y,w,h}`; `manual()` a partir de 3 toques), `Speech.kt` (`SentenceChunker`
  para hablar mientras se genera, `SpeechText` quita Markdown, `Expressions`, `Visemes` y
  `MouthTrack`: forma de la boca por letra con transición suave) y `AvatarStore.kt` (varios
  avatares en `files/avatares/<id>/`, `activo.txt`, import/export `.wbavatar` = ZIP con
  `avatar.json` + imagen; nombres de entrada saneados, límite 20 MB).
- **App**: `AvatarView` (deformación con `Canvas.drawBitmapMesh` 20×20: mandíbula, labios,
  comisuras y cejas; interior de la boca con degradado al color de los labios; párpados con el
  color de la piel; objetos con ojos y boca de dibujo; personaje integrado = libro; ~30 fps solo
  mientras es visible), `AvatarSpeaker` (TextToSpeech; `onRangeStart` reinicia la pista de la boca
  en cada palabra), `AvatarSession` (en `ReaderActivity` y `AiActivity`: tokens →
  `Reasoning.StreamFilter` → frases → voz; vistas solo voz / junto / pantalla completa en un
  `Dialog`), `AvatarActivity` (crear, colocar, voces, importar/exportar). Sin visión: detector
  `android.media.FaceDetector`. Manifiesto: `<queries>` para TTS y reconocimiento de voz.
- **Escritorio** (`src/avatar.py` = misma lógica y formato; `src/avatar_render.py` = dibujo con
  Pillow: busto recortado, mandíbula desplazada con máscara suavizada, párpados, cejas, dibujo
  animado; `src/tts.py` = SAPI 5 por PowerShell + C# con `SpeakProgress` por palabra en Windows,
  `espeak-ng` en Linux con tiempo estimado, o solo subtítulos; `src/avatar_gui.py` = ventana Tk
  que lee EPUB con `epub_chapters`). `--avatar [EPUB]`.
- **Compatibilidad**: `tests/fixtures/avatar/ejemplo.wbavatar` lo importan las pruebas de los dos
  lados (`tests/test_avatar.py` y `AvatarStoreTest`).


### 7.10 Infinito Avatares integrado y IA de imágenes (1.10.0)

Infinito Avatares (Go, MIT, `github.com/JosebaMuro/9000-tokens`, ref fijada en
`tools/build_infinito.sh`) va dentro en su versión ligera, sin FreeLLMAPI: un binario de unos 17 MB.

- **Binarios**: `tools/build_infinito.sh linux|windows|android` deja
  `packaging/infinito/infinito-avatares[.exe]` o `android/build/jniLibs/arm64-v8a/libinfinitoavatares.so`
  (`GOOS=android`, `CGO_ENABLED=0`). `tools/build_sdcpp.sh linux|windows|android` compila
  `sd-server` de stable-diffusion.cpp (MIT, commit fijado), solo CPU, estático, sin OpenMP. En el PC
  usa AVX2. En Android es `libsdserver.so` con API 28, por `posix_spawn`. PyInstaller los mete en
  `infinito/` y `sdcpp/`. `WBA_REQUIRE_AVATARES=1` hace que la compilación falle si faltan, y el CI lo activa.
  Android los ejecuta desde `nativeLibraryDir` (`extractNativeLibs`).
- **Formato muse-avatar**: carpeta o ZIP con `avatar.json` (`format`, `id`, `name`, `still`,
  `states{estado: ruta}`, `custom_states[]`), `avatar.png|webp` y `animations/<estado>.(mp4|gif|webm|webp)`.
  Estados: `waking`, `idle`, `connecting`, `working`, `waiting_for_subagents`, `making_something`,
  `milestone_level_up`, más los propios, como `x-<id>`. Con reservas (`connecting→idle`,
  `waiting_for_subagents→working`…). `waking` y `milestone` se reproducen una vez. Python: `src/muse.py`.
  Kotlin: `core/avatar/Muse.kt`. Los dos importan con rutas saneadas y límites (200 MB por archivo, 1 GB en total).
- **Dónde viven**: `infinito/avatares/<id>/`, hermana de `avatares/`. Es el `INFINITO_HOME` del editor
  integrado, así que lo que crea el editor aparece en WBA sin copiar nada. `AvatarStore` lista
  los dos con el prefijo `infinito:`. La voz de WBA de un avatar animado va en `wba-voz.json`, dentro de su carpeta.
- **Editor integrado**: `muse.Editor` (escritorio) y `InfinitoEditorActivity` (Android, WebView)
  arrancan `infinito avatares --no-open` con `INFINITO_HOME`, `INFINITO_GUI_PORT` libre y
  `INFINITO_GUI_TOKEN` aleatorio. La URL es `http://127.0.0.1:PUERTO/app/#t=TOKEN&editor=1`. En Android,
  «Exportar» llama a `window.Android.saveFile` y copia el archivo a Descargas.
- **Reproducción**: `avatar_render.MuseRenderer` (Pillow para GIF/WebP; ffmpeg a 15 fps para
  MP4/WebM, con caché de 4 clips) y `MusePlayer.kt` (`AnimatedImageDrawable` desde API 28, `Movie`
  para GIF por debajo y `TextureView`+`MediaPlayer` para MP4). La sesión del avatar marca `working` al
  hablar, `waiting_for_subagents` mientras piensa y `milestone_level_up` al terminar.
- **IA de imágenes (poses)**: el editor llama a `POST {freellmapi.url}/v1/images/generations`
  (`prompt`, `image` en data URL, `b64_json`). WBA escribe en `INFINITO_HOME/config.json` un
  `freellmapi` que apunta a su **puente** local (`images.ImageBridge` en el escritorio y
  `ApiServer(images=…)` en Android), con una clave de sesión. El puente usa `ImageRouter`:
  primero lo local, si «probar primero lo local» está activo; luego FreeLLMAPI
  (`/v1/images/generations`) y luego Google (`gemini-2.5-flash-image`, `generateContent` con
  `responseModalities` IMAGE). Si una fuente falla, prueba la siguiente.
- **Motor local**: `src/sdlocal.py` / `SdLocalEngine.kt` arrancan `sd-server -m sd_turbo-f16-q8_0.gguf
  --steps 4 --cfg-scale 1.0 --strength 0.6 -W 512 -H 512` bajo demanda en un puerto libre y esperan a
  que `/v1/models` liste el modelo. Las poses van a `/v1/images/edits` (multipart `image[]`, imagen
  recortada a 512×512) y sin imagen, a `/v1/images/generations`. El modelo (Green-Sky/SD-Turbo-GGUF,
  2.023.745.376 bytes, SHA-256 `d50be765…1580`) se descarga, se puede reanudar y se comprueba.
  Se guarda en `modelos-imagen/`. Licencia de SD-Turbo: Stability AI Community License (uso no
  comercial o con ingresos < 1 M$ al año). «Tu servidor local» (`LocalServer` / `LocalSdServer`)
  sustituye al motor integrado.
- **Pruebas**: `tests/test_muse.py` (paquetes, editor real creando un avatar, poses con IA a través
  del puente, `LocalSD` con un sd-server falso `tests/fixtures/sdcpp/fake_sd_server.py`) y
  `MuseTest`, `ImagesTest` y `SdServerTest` en Kotlin.
