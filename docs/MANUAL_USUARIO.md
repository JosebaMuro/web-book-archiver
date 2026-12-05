# Manual de Usuario — Web Book Archiver

Versión 1.1.0

## 1. ¿Qué hace esta herramienta?

**Web Book Archiver** recorre un sitio web y lo convierte en un libro para leer sin conexión.
Funciona tanto con páginas HTML clásicas como con aplicaciones modernas hechas en React, Vue,
Angular o con contenido cargado por JavaScript.

Durante el proceso:

1. Visita las páginas del sitio siguiendo sus enlaces internos.
2. Elimina publicidad, banners de cookies, menús, pies de página y rastreadores.
3. Descarga las imágenes, y si quieres también los audios y vídeos.
4. Encuaderna todo el contenido limpio en un **EPUB** (libro electrónico) y un **PDF**
   con portada, índice navegable y numeración de páginas.

Una vez generado, el resultado se lee **100 % sin conexión**.

> Usa la herramienta solo con sitios cuyo contenido tengas derecho a copiar para uso
> personal, y respeta sus condiciones de uso. Por defecto se respeta `robots.txt`.

---

## 2. Instalación

Elige el paquete que corresponde a tu sistema. Todos incluyen Python y las librerías
necesarias: **no hace falta instalar Python**.

| Sistema | Paquete | Cómo instalar |
|---|---|---|
| Windows 10/11 (64 bits) | `web-book-archiver-1.1.0-win64.msi` | Doble clic y seguir el asistente. Después abre «Web Book Archiver (consola)» desde el menú Inicio. |
| Windows (portable) | `web-book-archiver-1.1.0-win64.exe` | Un solo fichero, sin instalación: se ejecuta desde una consola (`cmd` o PowerShell). |
| Windows (portable, carpeta) | `web-book-archiver-1.1.0-win64-portable.zip` | Descomprimir y ejecutar `web-book-archiver.exe` desde una consola. Arranca más rápido que el `.exe` único. |
| Debian / Ubuntu / Mint | `web-book-archiver_1.1.0_amd64.deb` | `sudo apt install ./web-book-archiver_1.1.0_amd64.deb` |
| Cualquier Linux (AppImage) | `web-book-archiver-1.1.0-x86_64.AppImage` | `chmod +x` y ejecutar. No instala nada. |
| Cualquier Linux (instalador) | `web-book-archiver-1.1.0-linux-x86_64.run` | `sh web-book-archiver-1.1.0-linux-x86_64.run` |
| Desde el código fuente | `web-book-archiver-1.1.0-src.zip` | Ver apartado 2.3. |

Los paquetes Linux funcionan en distribuciones con glibc 2.35 o superior
(Ubuntu 22.04+, Debian 12+, Fedora 36+, Linux Mint 21+…).

> **Windows y el `.exe`**: es un programa de consola. Si haces doble clic se abre y se
> cierra enseguida; ábrelo desde `cmd`/PowerShell, o usa el acceso «Web Book Archiver
> (consola)» que crea el `.msi`. Al no estar firmado digitalmente, SmartScreen puede
> avisar la primera vez («Más información» → «Ejecutar de todas formas»).

### 2.1 Primer uso: descargar el navegador (recomendado)

Para leer webs que se generan con JavaScript, la herramienta usa un Chromium sin ventana.
Se descarga **una sola vez** (unos 150 MB):

```bash
web-book-archiver --install-browser
```

Si no lo instalas, la herramienta sigue funcionando con el **motor estático**, que es
más rápido y ligero pero no ejecuta JavaScript (sirve para la mayoría de blogs,
documentación y webs clásicas).

### 2.2 Desinstalar

- **MSI**: Panel de control → Aplicaciones → Web Book Archiver → Desinstalar.
- **.deb**: `sudo apt remove web-book-archiver`
- **.run**: `sh web-book-archiver-1.1.0-linux-x86_64.run -- --uninstall`
- **AppImage / .exe portable / zip**: borrar el fichero o la carpeta.
- El Chromium descargado está en `~/.cache/ms-playwright` (Linux) o
  `%LOCALAPPDATA%\ms-playwright` (Windows); puedes borrar esa carpeta.

### 2.3 Instalación desde el código fuente

Requiere **Python 3.10 o superior**.

**Linux / macOS**

```bash
unzip web-book-archiver-1.1.0-src.zip && cd web-book-archiver-1.1.0
./scripts/install.sh
source .venv/bin/activate
python main.py https://ejemplo.com
```

**Windows (CMD o PowerShell)**

```bat
scripts\install.bat
.venv\Scripts\activate.bat
python main.py https://ejemplo.com
```

Para generar PDF desde el código fuente, WeasyPrint necesita la librería Pango:

- Debian/Ubuntu: `sudo apt install libpango-1.0-0 libpangoft2-1.0-0 libharfbuzz0b`
- Fedora: `sudo dnf install pango`
- macOS: `brew install pango`
- Windows: instalar MSYS2 y `pacman -S mingw-w64-x86_64-pango` (los paquetes `.exe`/`.msi` ya lo incluyen).

En este manual se usa el nombre `web-book-archiver`. Si trabajas con el código fuente,
sustitúyelo por `python main.py`.

---

## 3. Uso básico

```bash
web-book-archiver https://ejemplo.com
```

Se crea la carpeta `salida_archivo/` con:

| Fichero | Contenido |
|---|---|
| `ejemplo_com.epub` | Libro electrónico para lectores de eBooks, móviles o tabletas. |
| `ejemplo_com.pdf` | PDF A4 con portada, índice con números de página y pie de página. |
| `media/` | Imágenes, audios y vídeos descargados. |
| `crawl_state.json` | Punto de guardado para reanudar si interrumpes el proceso. |

Puedes escribir la URL sin `https://` (por ejemplo `ejemplo.com/docs`): se añade sola.

Mientras trabaja, el programa muestra una línea por página:

```
[i] Motor: Chromium (Playwright)
[1/25] (prof. 0) https://ejemplo.com/
[2/25] (prof. 1) https://ejemplo.com/guia
[-] Sin contenido editorial: https://ejemplo.com/login
[=] Contenido duplicado, se omite: https://ejemplo.com/guia?pagina=1
[OK] EPUB generado: /home/ana/salida_archivo/ejemplo_com.epub
[OK] PDF generado: /home/ana/salida_archivo/ejemplo_com.pdf
```

---

## 4. Opciones disponibles

| Parámetro | Descripción | Valor por defecto |
|---|---|---|
| `url` | URL inicial del sitio web a capturar. | (obligatorio) |
| `-o`, `--output` | Carpeta donde se guardan los resultados. | `salida_archivo` |
| `-n`, `--max-pages` | Número máximo de páginas con contenido. | `25` |
| `--max-depth` | Profundidad máxima de enlaces desde la página inicial (0 = solo la inicial). | `4` |
| `-d`, `--delay` | Pausa en segundos entre páginas (evita saturar o ser bloqueado). | `0.8` |
| `--timeout` | Tiempo máximo de espera por página, en milisegundos. | `25000` |
| `--prefix` | Restringe el rastreo a una subruta (ej. `/docs/`). | sin restricción |
| `--subdomains` | Permite rastrear subdominios del mismo dominio (`blog.`, `docs.`…). | desactivado |
| `--no-av` | No descarga audio ni vídeo (solo guarda el enlace). | descarga activada |
| `--max-media-mb` | Tamaño máximo por fichero multimedia, en MB (`0` = sin límite). | `200` |
| `--no-resume` | Ignora `crawl_state.json` y empieza desde cero. | reanudación activa |
| `--format` | Qué generar: `both`, `epub` o `pdf`. | `both` |
| `--title` | Título de la portada y de los metadatos del libro. | `Archivo de <dominio>` |
| `--author` | Autor que figura en los metadatos del EPUB. | `Web Book Archiver` |
| `--engine` | Motor: `auto`, `browser` (Chromium, ejecuta JavaScript) o `static` (sin JavaScript). | `auto` |
| `--browser-path` | Usar un Chrome/Chromium ya instalado en vez del descargado. | — |
| `--install-browser` | Descarga Chromium y sale. | — |
| `--rebuild` | No rastrea: regenera EPUB/PDF desde el `crawl_state.json` de `-o`. | — |
| `--ignore-robots` | No respeta `robots.txt` (úsalo solo si tienes permiso). | se respeta |
| `--insecure` | Acepta certificados HTTPS no válidos (webs internas, pruebas). | desactivado |
| `-q`, `--quiet` | Muestra solo errores y resultados finales. | — |
| `-V`, `--version` | Muestra la versión. | — |
| `-h`, `--help` | Muestra la ayuda. | — |

**Motor `auto`**: usa Chromium si está instalado; si no, avisa y continúa con el motor
estático.

---

## 5. Ejemplos prácticos

**1. Archivar solo la sección de documentación de una web**

```bash
web-book-archiver https://docs.ejemplo.com/guia --prefix /guia -n 50 --title "Guía Oficial"
```

**2. Capturar un blog sin vídeos pesados y generar solo EPUB**

```bash
web-book-archiver https://miblog.es --no-av --format epub -o ./libros_blog
```

**3. Reanudar un rastreo interrumpido**

Vuelve a ejecutar el mismo comando con el mismo `-o`. El programa lee
`crawl_state.json` y continúa con las páginas pendientes sin repetir las ya guardadas.
Puedes aumentar `-n` para ampliar un archivo ya hecho:

```bash
web-book-archiver https://miblog.es -o ./libros_blog -n 100
```

Si pulsas **Ctrl+C**, el progreso se guarda y se generan los libros con lo obtenido.

**4. Una web hecha con React/Vue (SPA)**

```bash
web-book-archiver --install-browser      # solo la primera vez
web-book-archiver https://app.ejemplo.com --engine browser
```

**5. Equipo sin Chromium o servidor sin entorno gráfico**

```bash
web-book-archiver https://ejemplo.com --engine static
```

**6. Cambiar el título sin volver a descargar**

```bash
web-book-archiver --rebuild -o ./libros_blog --title "Mi blog 2026"
```

**7. Usar el Chrome que ya tengo instalado**

```bash
web-book-archiver https://ejemplo.com --browser-path "C:\Program Files\Google\Chrome\Application\chrome.exe"
```

---

## 6. Solución de problemas

| Síntoma | Causa y solución |
|---|---|
| `No se pudo iniciar Chromium … se usa el motor estático` | Falta el navegador. Ejecuta `web-book-archiver --install-browser` o usa `--browser-path`. |
| `[!] No se obtuvo contenido editorial válido` | La web necesita JavaScript (prueba `--engine browser`), está bloqueada por `robots.txt`, o la URL redirige a otro dominio. |
| `Bloqueada por robots.txt` | El sitio pide no ser rastreado en esa ruta. Respétalo, o usa `--ignore-robots` solo con permiso del propietario. |
| `Error generando PDF con WeasyPrint` | Desde el código fuente: instala Pango (apartado 2.3). El EPUB se genera igualmente. |
| Faltan páginas | Aumenta `-n` o `--max-depth`; revisa `--prefix`; usa `--subdomains` si el contenido está en otro subdominio. |
| El sitio me bloquea (errores HTTP 403/429) | Aumenta `--delay` (por ejemplo `-d 3`). |
| Quiero empezar de cero | Añade `--no-resume` o borra `crawl_state.json`. |
| Caracteres raros en la consola de Windows | Ejecuta `chcp 65001` antes del programa o usa Windows Terminal. |

### Códigos de salida (para scripts)

| Código | Significado |
|---|---|
| `0` | Todo correcto. |
| `1` | Error (no se pudo iniciar el motor, o falló la generación de EPUB/PDF). |
| `2` | No se obtuvo contenido. |
| `64` | Parámetros incorrectos. |

---

## 7. Android

No existe una versión APK: el programa depende de un navegador Chromium controlado por
Playwright y de la librería gráfica Pango, que no funcionan dentro de una app Android.
Los detalles y las alternativas están en la documentación técnica (apartado
«Distribución → Android»). Lo práctico es generar el EPUB en el ordenador y copiarlo al
móvil: cualquier lector de EPUB para Android (Google Play Libros, Moon+ Reader,
ReadEra…) lo abre sin conexión.
