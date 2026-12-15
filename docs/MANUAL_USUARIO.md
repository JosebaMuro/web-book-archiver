# Manual de Usuario — Web Book Archiver

Versión 1.6.0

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
| Windows 10/11 (64 bits) | `web-book-archiver-1.7.3-win64.msi` | Doble clic y seguir el asistente. Crea en el menú Inicio y en el escritorio el acceso «Web Book Archiver», que abre la ventana. |
| Windows (portable) | `web-book-archiver-1.7.3-win64.exe` | Un solo fichero, sin instalación: doble clic abre la ventana; desde una consola funciona como línea de comandos. |
| Windows (portable, carpeta) | `web-book-archiver-1.7.3-win64-portable.zip` | Descomprimir y abrir `web-book-archiver-gui.exe` (ventana). `web-book-archiver.exe` es la versión de consola. Arranca más rápido que el `.exe` único. |
| Debian / Ubuntu / Mint | `web-book-archiver_1.7.3_amd64.deb` | `sudo apt install ./web-book-archiver_1.7.3_amd64.deb`. Aparece en el menú de aplicaciones. |
| Cualquier Linux (AppImage) | `web-book-archiver-1.7.3-x86_64.AppImage` | `chmod +x` y doble clic (abre la ventana). No instala nada. |
| Cualquier Linux (instalador) | `web-book-archiver-1.7.3-linux-x86_64.run` | `sh web-book-archiver-1.7.3-linux-x86_64.run`. Añade los accesos al menú de aplicaciones. |
| Desde el código fuente | `web-book-archiver-src.zip` | Ver apartado 2.3. |

Los paquetes Linux funcionan en distribuciones con glibc 2.35 o superior
(Ubuntu 22.04+, Debian 12+, Fedora 36+, Linux Mint 21+…).

> **Windows**: al no estar firmado digitalmente, SmartScreen puede avisar la primera vez
> («Más información» → «Ejecutar de todas formas»). El `.msi` también crea «Web Book
> Archiver (terminal)» y «Web Book Archiver (consola)» en el menú Inicio.

### 2.1 El navegador para webs con JavaScript

Para leer webs que se generan con JavaScript, la herramienta usa un Chromium sin ventana.
Desde la 1.7.2, si no lo has descargado, usa automáticamente el navegador que ya tengas:
**Edge, Chrome o Brave** y, si no hay ninguno, **Firefox** (en Linux, Chromium, Chrome o
Firefox). Con el motor **firefox** (`--engine firefox`) se usa siempre Firefox; los paquetes
incluyen geckodriver, así que no hay que descargar nada. Si no hay ningún navegador, se descarga **una sola vez** (unos 150 MB) con *Herramientas › Instalar Chromium*
en la ventana (la propia ventana lo ofrece si hace falta), el botón «Instalar Chromium» de
la terminal o:

```bash
web-book-archiver --install-browser
```

Se guarda en `%LOCALAPPDATA%\ms-playwright` (Windows) o `~/.cache/ms-playwright` (Linux),
así sirve para todas las versiones del programa, también para el `.exe` único.

Si no lo instalas, la herramienta sigue funcionando con el **motor estático**, que es
más rápido y ligero pero no ejecuta JavaScript (sirve para la mayoría de blogs,
documentación y webs clásicas).

### 2.2 Desinstalar

- **MSI**: Panel de control → Aplicaciones → Web Book Archiver → Desinstalar.
- **.deb**: `sudo apt remove web-book-archiver`
- **.run**: `sh web-book-archiver-1.6.0-linux-x86_64.run -- --uninstall`
- **AppImage / .exe portable / zip**: borrar el fichero o la carpeta.
- El Chromium descargado está en `~/.cache/ms-playwright` (Linux) o
  `%LOCALAPPDATA%\ms-playwright` (Windows); puedes borrar esa carpeta.

### 2.3 Instalación desde el código fuente

Requiere **Python 3.10 o superior**.

**Linux / macOS**

```bash
unzip web-book-archiver-src.zip && cd web-book-archiver-1.7.3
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

La ventana usa Tkinter, que viene con Python en Windows y macOS; en Debian/Ubuntu
instala `sudo apt install python3-tk`. La interfaz de terminal usa `textual` (ya está en
`requirements.txt`).

En este manual se usa el nombre `web-book-archiver`. Si trabajas con el código fuente,
sustitúyelo por `python main.py`.

---

## 3. Las tres formas de usarlo: ventana, terminal y línea de comandos

Desde la versión 1.7.1 el programa de escritorio tiene tres interfaces. Todas hacen lo
mismo y guardan los mismos ficheros:

| Interfaz | Cómo se abre | Para quién |
|---|---|---|
| **Ventana (GUI)** | Acceso «Web Book Archiver» del menú Inicio / escritorio / menú de aplicaciones, doble clic en el `.exe` o el AppImage, o `web-book-archiver --gui` | La forma más cómoda. |
| **Terminal (TUI)** | Acceso «Web Book Archiver (terminal)» o `web-book-archiver --tui` | Servidores por SSH o quien prefiera el teclado. |
| **Avatar lector** | Ventana › Herramientas › Avatar lector, o `web-book-archiver --avatar [libro.epub]` | Escuchar un libro leído por tu avatar (ver 3.3). |
| **Línea de comandos (CLI)** | `web-book-archiver https://ejemplo.com …` | Scripts y automatización (apartados 4 a 6). |

### 3.1 Ventana

1. Escribe la **dirección web** y pulsa **Archivar** (o Intro).
2. **Guardar en** es la carpeta base (por defecto `Documentos/Web Book Archiver`). Dentro se
   crea una subcarpeta por sitio, por ejemplo `ejemplo_com/`, así cada web se puede reanudar.
3. **Alcance**: páginas máximas, profundidad, «Todo el dominio», prefijo de ruta, pausa y subdominios.
4. **Resultado y motor**: EPUB, PDF y grafo de conocimiento; motor auto, Chromium o estático;
   sin audio/vídeo; empezar de cero; aceptar certificados no válidos.
5. El registro de abajo muestra cada página. **Detener** termina la página en curso, guarda el
   progreso y encuaderna lo descargado; si se pulsa otra vez («Forzar cierre») corta al momento.
6. **Abrir carpeta** abre la carpeta con los libros.

Menús: *Archivo › Regenerar libros de la carpeta…* (como `--rebuild`), *Herramientas ›
Instalar Chromium* (como `--install-browser`) y *Ayuda › Manual de usuario (PDF)*.

### 3.1.0 Índice primero (capítulos en orden)

Con «Índice primero» (activado por defecto; `--order index`) el trabajo va en dos fases:

1. **Índice**: se recogen las direcciones del sitio (sitemap y enlaces de cada página, sin
   descargar imágenes) y se ordenan por su ruta, con los números en orden natural
   (`cap-2` antes que `cap-10`). Se guarda en `indice_urls.txt`.
2. **Lectura**: las páginas se leen y archivan en ese orden; lo que aparezca después
   (por ejemplo, enlaces que solo crea JavaScript) se coloca en su sitio del índice.

Así los capítulos del EPUB y del PDF salen correlativos. Con `--order crawl` se usa el
orden antiguo (según se van encontrando los enlaces).

### 3.1.1 Volúmenes (archivos grandes)

Si el archivo es muy grande, el trabajo se reparte en **volúmenes** de como mucho 500 MB
(aproximado) sin cortar ningún capítulo. El número total de volúmenes se decide antes de
empezar a encuadernar y cada volumen lleva su EPUB, su PDF y su grafo, con el sufijo
«volumen X de N»: `ejemplo_com - volumen 1 de 3.pdf`, `ejemplo_com - volumen 1 de 3.epub`,
`ejemplo_com - volumen 1 de 3.grafo.zip`… El título de cada libro dice «Volumen X de N
(capítulos A–B)». Con un solo volumen no se añade sufijo.

Al terminar cada volumen se **libera espacio y memoria**: se borran las imágenes, audio y
vídeo descargados que ya no usa ningún volumen pendiente, y se suelta la memoria de ese
volumen antes de seguir con el siguiente. Al acabar el último se borran también los datos
de trabajo (`media/` y, en escritorio, `crawl_state.json`). Los libros y grafos generados
no se borran nunca. Si detienes el archivado, no se borra nada, para poder reanudarlo.

El tamaño se cambia en «Volúmenes de máx. (MB)» (0 = uno solo) o con `--volume-mb 300`;
`--volume-chapters 200` limita además los capítulos por volumen. En escritorio, para poder
regenerar después los libros con «Regenerar libros» (`--rebuild`), desmarca «Liberar espacio
al terminar cada volumen» (`--conservar-trabajo`).

En **Android** la app evalúa al empezar la RAM libre del móvil y se reserva una **memoria de
trabajo de como mucho 3 GB**: la mitad de la RAM libre (menos en móviles con poca RAM o si
Android avisa de memoria baja). Con menos RAM también funciona, con volúmenes PDF más
pequeños (de 60 a 300 MB según la reserva). Entre volumen y volumen se vuelve a medir y, si
el sistema va más justo, la reserva baja. Cada página se guarda en disco, así que puede
archivar webs de miles de páginas sin cerrarse; las fotos muy grandes se reducen dentro del
PDF. Al terminar, el texto se conserva para «Leer con IA» y el siguiente archivado de esa
web empieza de cero.

**Webs que no caben (Android).** Si lo descargado llena el espacio de trabajo, la app no se
para: encuaderna lo que ya tiene en volúmenes, borra lo descargado, libera la RAM y sigue
rastreando, parte a parte, hasta terminar la web. Mientras trabaja, los archivos se llaman
`ejemplo_com - volumen 1 de.pdf`, `ejemplo_com - volumen 2 de.pdf`… porque aún no se sabe
cuántos habrá; al terminar se renombran todos de golpe a `… volumen 1 de 7.pdf`. Dentro del
libro el título dice «Volumen 1 (capítulos A–B)». Si lo detienes, al reanudar sigue por el
volumen siguiente. Los libros terminados no cuentan en el espacio de trabajo.

Además, el espacio de trabajo de cada web es como mucho **5 GB** en el móvil (en total, como mucho 8 GB: 5 GB de
almacenamiento y 3 GB de RAM). Si el móvil no tiene 5 GB libres, la app avisa y ofrece usar
el espacio disponible dejando siempre libre un margen para que el sistema siga estable (1 GB
o el 10 % del almacenamiento, lo que sea mayor). Si aceptas, probablemente saldrán más
volúmenes, más pequeños, e irá más despacio (más partes y más pasadas de encuadernado), pero
se archiva la web entera. Si ni así llega a 512 MB, no empieza. El rastreo usa la mitad y deja
el resto para encuadernar. Solo se para del todo si en el móvil quedan menos de 300 MB libres.

### 3.2 Terminal

Los mismos campos en una pantalla de texto. Se navega con Tab / Mayús+Tab, Espacio marca
casillas e Intro en la dirección empieza. Atajos: **Ctrl+R** archivar, **Ctrl+S** detener
(dos veces fuerza el cierre), **Ctrl+O** abrir la carpeta y **Ctrl+Q** salir. También
funciona con el ratón.

---

### 3.3 Avatar lector (1.9.0)

Menú **Herramientas › Avatar lector** (o `web-book-archiver --avatar [libro.epub]`): un
personaje lee en voz alta un libro EPUB, frase a frase, moviendo la boca al ritmo de la voz,
parpadeando y cambiando de expresión (sonríe con las exclamaciones, inclina la cabeza con las
preguntas, pone cara de pena con «lo siento»…). Es la misma idea que los avatares de Muse,
pero todo se hace en el equipo, sin conexión.

- **Abrir libro (EPUB)…**, elegir capítulo y **Leer**. Al terminar un capítulo sigue con el
  siguiente. También puedes pegar un texto en el cuadro y pulsar «Leer». **Pantalla completa**
  pone el avatar grande, cara a cara.
- **Nuevo desde imagen…**: cualquier imagen sirve (foto, dibujo, animal u objeto). Si tiene
  cara, haz clic en un ojo, en el otro y en la boca; si es un objeto, pulsa «Es un objeto» y
  llevará ojos y boca de dibujo animado. Sin avatar propio se usa el personaje integrado (un libro).
- **Importar… / Exportar…**: los avatares se guardan como archivo `.wbavatar` y sirven también en
  la app Android (y al revés: un avatar creado en el móvil, donde la IA localiza la cara sola,
  se importa en el ordenador).
- **Voz**: en Windows, las voces del sistema (Configuración › Hora e idioma › Voz; se pueden
  añadir voces en español). En Linux hace falta **espeak-ng** (`sudo apt install espeak-ng`; el
  paquete .deb lo recomienda). Sin voz, el avatar lee con subtítulos. Velocidad y tono ajustables
  (en Windows el tono no cambia).
- Los avatares se guardan en `%APPDATA%\web-book-archiver\avatares` (Windows) o
  `~/.local/share/web-book-archiver/avatares` (Linux).

### 3.4 Infinito Avatares: avatares animados (1.10.0)

WBA lleva dentro **Infinito Avatares** (versión ligera), el editor de avatares animados de
Infinito. Ábrelo desde **Avatar lector › Crear y editar avatares animados (Infinito Avatares)…**,
desde **Herramientas › Infinito Avatares** o con `web-book-archiver --avatares`. Se abre en tu
navegador, solo para tu equipo (127.0.0.1, con una clave de sesión).

- En el editor subes una imagen y eliges el estilo. Crea un clip para cada estado: despertando,
  en reposo, conectando, pensando, trabajando, creando y celebrando (y los estados propios que añadas).
- El avatar aparece solo en la lista del Avatar lector. Al leer, cambia de clip según lo que
  hace: trabajando mientras habla, en reposo en las pausas y celebrando al terminar.
- **Importar…** acepta también paquetes de Infinito/Muse (`.zip` con `avatar.json` y
  `animations/`); **Exportar…** guarda los avatares animados en ese formato, que sirve en
  Infinito y en la app Android.
- Los clips MP4 necesitan **ffmpeg** (`sudo apt install ffmpeg`, o ffmpeg.exe en el PATH de
  Windows). Los GIF y WebP funcionan sin él.
- Los avatares animados se guardan junto a los demás, en la carpeta `infinito/avatares`.

**IA para las poses.** El botón de IA del editor redibuja el avatar en poses distintas. Se
configura en **Avatar lector › IA para las poses…**:

- **Motor integrado** (stable-diffusion.cpp con SD-Turbo): pulsa «Descargar SD-Turbo (2 GB)» una
  vez y funcionará sin internet. Cada pose tarda unos segundos con un buen procesador (la
  primera, más, mientras carga el modelo).
- **Tu servidor local** (opcional): la dirección de un sd-server, LocalAI u otro servidor con la
  API de imágenes de OpenAI. Si la pones, se usa en vez del motor integrado.
- **En internet**: la URL y la clave de tu **FreeLLMAPI**, o una clave de **Google AI Studio**.
- «Probar primero lo local» decide el orden. Si una fuente falla, se prueba la siguiente. Las
  claves se guardan en `ia-imagenes.json`, que solo puede leer tu usuario.

## 4. Uso básico (línea de comandos)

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

## 5. Opciones disponibles

| Parámetro | Descripción | Valor por defecto |
|---|---|---|
| `url` | URL inicial del sitio web a capturar. | (obligatorio) |
| `-o`, `--output` | Carpeta donde se guardan los resultados. | `salida_archivo` |
| `-n`, `--max-pages` | Número máximo de páginas con contenido (`0` = sin límite). | `25` |
| `--max-depth` | Profundidad máxima de enlaces desde la página inicial (0 = solo la inicial, `-1` = sin límite). | `4` |
| `--todo-el-dominio`, `--whole-domain` | Recorre todo el dominio de la URL inicial, sin límite de páginas ni de profundidad (igual que `-n 0 --max-depth -1`). Los subdominios solo con `--subdomains`. | desactivado |
| `-d`, `--delay` | Pausa en segundos entre páginas (evita saturar o ser bloqueado). | `0.8` |
| `--timeout` | Tiempo máximo de espera por página, en milisegundos. | `25000` |
| `--prefix` | Restringe el rastreo a una subruta (ej. `/docs/`). `--prefix /` recorre la web entera. | sin restricción, salvo en webs de documentación con versión en la ruta (ver nota) |
| `--subdomains` | Permite rastrear subdominios del mismo dominio (`blog.`, `docs.`…). | desactivado |
| `--no-av` | No descarga audio ni vídeo (solo guarda el enlace). | descarga activada |
| `--max-media-mb` | Tamaño máximo por fichero multimedia, en MB (`0` = sin límite). | `200` |
| `--no-resume` | Ignora `crawl_state.json` y empieza desde cero. | reanudación activa |
| `--format` | Qué generar: `epub`, `pdf`, `grafo`, `both` (EPUB+PDF) o `all`; se pueden combinar con comas (`epub,grafo`). | `both` |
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

**Nota sobre `--prefix`:** en webs de documentación con idioma o versión al principio de la ruta (`docs.python.org/es/3.14/`, `proyecto.readthedocs.io/en/latest/`…), cada página enlaza a todas las demás versiones e idiomas. Si no indicas `--prefix` (y no usas `--whole-domain`), se archiva solo la versión de la dirección inicial (`/es/3.14`) y el registro lo avisa. `--prefix /` desactiva este ajuste.

**Motor `auto`**: usa Chromium si está instalado; si no, avisa y continúa con el motor
estático.

**Grafo de conocimiento** (`--format grafo`, desde 1.7.0): además de los libros genera
un mapa de lo archivado, con páginas, secciones, conceptos clave y archivos multimedia
unidos por sus relaciones (enlaces, «contiene», «menciona», «incluye»…):

- `<nombre>.grafo.html`: visor interactivo que se abre con cualquier navegador, sin
  conexión. Arrastra para moverte, rueda o pellizco para acercar, busca por nombre,
  filtra por tipo y pulsa un nodo para ver su detalle, sus vecinos y la vista previa de
  la imagen, el audio o el vídeo.
- `<nombre>.grafo.json` y `<nombre>.graphml`: los mismos datos para Gephi, yEd, Neo4j,
  Obsidian u otros programas.
- `<nombre>.grafo.zip`: todo lo anterior más la carpeta `media/` con los archivos
  multimedia, listo para copiar a otro equipo.

---

## 6. Ejemplos prácticos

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

Recorrer un dominio entero (se puede cortar con Ctrl+C y reanudar después):

```bash
web-book-archiver https://www.wikipedia.org --todo-el-dominio -o ./wikipedia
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

## 7. Solución de problemas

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

## 8. Android (app nativa)

Desde la versión 1.1.0 hay una app Android propia: `web-book-archiver-1.7.3-android.apk`
(carpeta `paquetes/`). Hace lo mismo que la versión de escritorio, con una pantalla
táctil en lugar de la línea de comandos. Desde la 1.2.0 incluye además **inteligencia
artificial propia** (ver 8.6) y desde la 1.3.0 un **navegador integrado mejorado** con
inicio de sesión en tus cuentas (ver 8.7). La 1.4.0 deja **FreeLLMAPI como API
predeterminada para leer y comprender** los libros, con los modelos ordenados por
razonamiento (ver 8.6, «Lectura y comprensión»). La 1.5.0 **limpia mejor el texto**: los
documentos ya no tienen párrafos vacíos, espacios dobles ni espacios antes de comas o
puntos; recupera el texto escrito sin párrafos (foros y blogs antiguos) y la IA recibe
el texto ordenado por secciones, con listas, tablas y pies de imagen. La 1.6.0 (también
en escritorio) **elimina los huecos en blanco del PDF**: los iconos de las listas y de los
menús ya no se copian, las miniaturas de las galerías se ponen en rejilla con su nombre
debajo, desaparecen los textos de iconos como «navigate_next» o «expand_more» y cada
capítulo empieza en una página nueva.

**Requisitos:** Android 8.0 o superior y el «WebView del sistema Android» actualizado
(viene de serie y se actualiza desde Google Play). El APK pesa unos 17 MB (el motor de
IA va dentro; los modelos se descargan aparte, solo si se usan).

### 8.1 Instalar

1. Copia el `.apk` al móvil (cable, correo, Drive…) o descárgalo directamente en él.
2. Ábrelo desde el gestor de archivos. Android pedirá permiso para «instalar apps de
   origen desconocido» para esa app (gestor de archivos o navegador): concédelo.
3. Si aparece Google Play Protect diciendo que no reconoce la app, pulsa
   «Más detalles › Instalar de todas formas». Es normal en apps que no vienen de la tienda.
4. Al abrirla por primera vez pide permiso para mostrar notificaciones (Android 13+):
   sirve para ver el progreso con la pantalla apagada. Se puede usar sin él.

Para actualizar a una versión futura basta con instalar el nuevo APK encima: se
conservan los libros y el progreso (siempre que esté firmado con la misma clave).

### 8.2 Uso

1. Escribe la dirección de la web (o, en el navegador del móvil, pulsa **Compartir ›
   Web Book Archiver** en la página que quieras: la dirección se rellena sola).
2. Ajusta, si quieres, el título, el número máximo de páginas, la profundidad, el
   prefijo de ruta y la pausa entre páginas (mismo significado que `-n`, `-d`,
   `--prefix` y `--delay` en la versión de escritorio). Si la dirección es de una
   documentación con idioma o versión en la ruta (por ejemplo
   `docs.python.org/es/3.14/`) y dejas el prefijo vacío, solo se archiva esa versión
   (`/es/3.14`); escribe `/` en el prefijo para recorrer todas.
3. Elige el **motor**:
   - **Navegador** (recomendado): carga cada página en un navegador invisible, así que
     funciona con webs hechas con JavaScript (React, Vue…). Bloquea la publicidad.
   - **Estático**: más rápido y gasta menos batería, pero no ejecuta JavaScript.
4. Marca **EPUB**, **PDF**, **Grafo de conocimiento** (o varios) y pulsa **Archivar**.
   El grafo se abre dentro de la app; si la IA está activada, además añade relaciones
   entre conceptos («se usa en», «es parte de»…) extraídas por el modelo.

Mientras se archiva, la pantalla queda fijada en el **registro** a pantalla casi completa
para ver el proceso en directo; el formulario y los resultados vuelven al terminar.

El archivado sigue en segundo plano aunque cambies de app o apagues la pantalla; la
notificación muestra el progreso y tiene un botón **Detener**. Si lo detienes (o se
corta), vuelve a pulsar **Archivar** con la misma dirección y la opción «Reanudar»
marcada: continúa donde se quedó.

**Todo el dominio**: marca la casilla «Todo el dominio» para que el límite sea el propio
dominio de la dirección (por ejemplo, `www.wikipedia.org`): se recorre entero, sin límite
de páginas ni de profundidad. Los subdominios solo entran con «Incluir subdominios».
En sitios grandes puede tardar días y ocupar mucho espacio: puedes detenerlo cuando
quieras y reanudarlo; los libros se generan con lo archivado hasta ese momento.

**URLs pendientes**: durante el archivado, el botón «URLs pendientes» despliega las
siguientes direcciones de la cola (las 300 primeras, numeradas) con el total en cola y
visitadas. La lista completa se guarda en `pending_urls.txt`, en la carpeta del libro
(en escritorio también, junto a `crawl_state.json`).

Opciones de la lista:

| Opción | Equivale a |
|---|---|
| Incluir subdominios | `--subdomains` |
| Descargar audio y vídeo | lo contrario de `--no-av` |
| Respetar robots.txt | lo contrario de `--ignore-robots` |
| Bloquear peticiones de publicidad | bloqueo de anuncios del motor navegador |
| Reanudar el rastreo anterior de esta web | lo contrario de `--no-resume` |
| Ignorar errores de certificado HTTPS | `--ignore-https-errors` |
| Guardar una copia en Descargas | (solo Android 10+) copia los libros a `Descargas/WebBookArchiver` |
| Añadir un resumen con IA a cada capítulo | pone al principio de cada capítulo un resumen de 2-4 frases (necesita la IA configurada, ver 7.6) |

### 8.3 Dónde quedan los libros

- En **Descargas/WebBookArchiver** (Android 10 o superior, si la opción está marcada).
- Siempre, dentro de la app. En «Libros generados» cada fichero tiene los botones
  **Abrir**, **Compartir** y **Guardar como…** (elige carpeta, tarjeta SD, Drive…).
- Menú **⋮ › Mis libros** lista todos los libros generados; desde ahí también se puede
  **borrar** una web (libros, imágenes y progreso guardado).

Para abrir el EPUB hace falta un lector (Google Play Libros, ReadEra, Moon+ Reader,
Lithium…). El PDF lo abre cualquier visor de PDF.

### 8.4 Diferencias con la versión de escritorio

- El PDF lo genera el motor de impresión de Android: tamaño A4, texto seleccionable e
  índice con enlaces, pero sin el «Página X de Y» al pie que pone WeasyPrint.
- No existe la opción `--rebuild` (regenerar sin descargar): basta con volver a pulsar
  **Archivar** con «Reanudar» marcado cuando el rastreo ya terminó; no se descarga de
  nuevo nada y se vuelven a generar los libros.
- Las carpetas de trabajo de una versión y otra no son intercambiables.

### 8.5 Problemas frecuentes en Android

| Síntoma | Solución |
|---|---|
| «No hay ninguna app instalada para abrir EPUB» | Instala un lector de EPUB (ver 8.3). |
| Se para al bloquear el móvil | Ajustes › Aplicaciones › Web Book Archiver › Batería › «Sin restricciones». Algunas marcas (Xiaomi, Huawei, Samsung) cierran apps en segundo plano de forma agresiva. |
| Webs con JavaScript salen vacías | Usa el motor **Navegador** y actualiza «Android System WebView» en Google Play. |
| «certificado HTTPS no válido» | Marca «Ignorar errores de certificado HTTPS» solo si confías en la web. |
| No veo la carpeta Descargas/WebBookArchiver | En Android 8 y 9 no se copia: usa **Guardar como…** |

También sigue siendo posible generar el libro en el ordenador y copiar el EPUB al
móvil.

### 8.6 Inteligencia artificial (modelo local y API tipo FreeLLMAPI)

Menú **⋮ › Inteligencia artificial**. La app puede funcionar de forma **autónoma**: el
modelo de lenguaje se ejecuta en el propio móvil, sin Internet ni cuentas. Además
ofrece ese modelo (y, si quieres, modelos gratuitos en la nube) como una **API
compatible con OpenAI** que pueden usar otras apps del móvil o de tu red.

**1. Descargar un modelo local.** En «Modelo local» pulsa **Descargar** en uno de la lista
(se descarga de Hugging Face, una sola vez; la descarga sigue con la pantalla apagada y
si se corta continúa donde se quedó; al terminar se comprueba que el archivo está íntegro):

La lista aparece ordenada por capacidad de razonamiento:

| Modelo | Tamaño | RAM recomendada | Comentario |
|---|---|---|---|
| **Qwen3 1.7B** | 1,1 GB | 3 GB | **recomendado para comprender**: piensa antes de responder (más lento) |
| Llama 3.2 3B | 2,0 GB | 6 GB | buena calidad, lento |
| Qwen2.5 1.5B | 986 MB | 3 GB | rápido y equilibrado, buen español |
| Gemma 3 1B | 806 MB | 3 GB | |
| Llama 3.2 1B | 808 MB | 3 GB | |
| Qwen2.5 0.5B | 398 MB | 2 GB | el más rápido, respuestas sencillas |

Para los resúmenes de cada capítulo, Qwen3 responde sin «pensar» para ir más rápido.

También puedes **Importar archivo .gguf** (cualquier modelo GGUF que tengas en el móvil)
o **Descargar desde URL**. En **Ajustes** se elige el contexto (memoria de la
conversación: más contexto = más RAM) y los hilos de CPU. El primer mensaje tarda unos
segundos más porque se carga el modelo en memoria.

**2. Probar.** En «Probar» elige el modelo (`auto`, `local`…), escribe y pulsa **Enviar**.
Debajo se ve qué modelo respondió y a cuántos tokens por segundo.

**3. Servidor API.** Pulsa **Activar**. Queda una notificación fija mientras está activo
(Android lo exige para que siga funcionando en segundo plano). Datos para otras apps:

- URL base: `http://127.0.0.1:3001/v1` (botón **Copiar URL**)
- Clave (API key): el token `freellmapi-…` (botón **Copiar token**; **Nuevo token** lo cambia)
- Modelo: `auto` (por defecto, los que mejor razonan primero, con reserva automática),
  `auto:smart`, `auto:fast`, `auto:reliable`, `auto:balanced` (las estrategias de
  FreeLLMAPI), `auto:lectura` (perfil de lectura), `local`, o `proveedor/modelo`
  (por ejemplo `groq/llama-3.3-70b-versatile`). Un perfil desconocido devuelve error 400.
  Cada respuesta lleva la cabecera `X-Routed-Via` con el modelo que respondió.
- Rutas: `GET /v1/models`, `POST /v1/chat/completions` (con y sin `stream`), `GET /health`

Funciona con cualquier app o librería que permita cambiar la URL de OpenAI (por ejemplo
clientes de chat como ChatBox, o `openai` en Python dentro de Termux). Con la casilla
**Accesible desde otros dispositivos de mi red** se puede usar desde el ordenador
(`http://IP-del-móvil:3001/v1`); actívala solo en redes de confianza.

**4. Proveedores gratuitos (opcional).** Si añades claves gratuitas (Google AI Studio,
Groq, Cerebras, OpenRouter, Mistral, GitHub Models, SambaNova, NVIDIA, Cohere, Hugging
Face, Z.ai, Moonshot), `auto` usa el mejor modelo disponible y, si uno agota su cuota o
falla, **salta solo al siguiente** (igual que FreeLLMAPI). El modelo local queda como
reserva final, o como primera opción si marcas «Usar primero el modelo local» en
Ajustes. Cada proveedor tiene un botón **Conseguir clave** (abre su web) y **Probar**.
También puedes añadir cualquier **servicio propio compatible con OpenAI** (Ollama o
LM Studio en tu ordenador, por ejemplo). Las claves se guardan cifradas en el móvil.

**Orden de los modelos.** Por defecto `auto` ordena **por razonamiento**: con la misma
fórmula que FreeLLMAPI (inteligencia 55 %, fiabilidad 35 %, velocidad 10 %), así que
primero van los modelos más capaces y los que «piensan» antes de responder (Gemini 2.5
Pro, GPT-5, DeepSeek V3.1, GPT-OSS 120B, Magistral…), y un modelo que falla mucho baja
puestos. En «Orden de "auto"» puedes elegir otra estrategia: Equilibrado, Velocidad,
Fiabilidad u Orden manual. Debajo se ve el orden que se está usando.

**Tu propio servidor FreeLLMAPI.** Si tienes FreeLLMAPI instalado en un ordenador o
servidor, en el primer proveedor de la lista, «FreeLLMAPI (tu servidor)», pon su URL
(`http://IP-del-ordenador:3001/v1`) y su clave unificada. Pasa a ser la API principal:
la app le pide `auto:smart` (que razone) y solo si falla usa los demás proveedores o el
modelo local.

**Lectura y comprensión.** Ya viene preconfigurado: todo lo relacionado con leer usa la
API FreeLLMAPI de la app con el perfil **`auto:lectura`** (modelos ordenados por
razonamiento, los de poco contexto al final y el modelo local como reserva). No hay que
activar el servidor para esto: solo tener un modelo local o alguna clave.

- Al archivar: casilla «Añadir un resumen con IA a cada capítulo».
- **Leer con IA:** menú ⋮ › Mis libros › elige un libro › **Leer con IA**:
  - **Resumen general y conceptos clave** del libro entero (usa los resúmenes de los
    capítulos si los hay).
  - **Preguntar al libro**: busca en el libro los fragmentos relacionados con tu
    pregunta, responde solo con lo que pone e indica los capítulos de donde lo saca.
  - **Explicar un capítulo** con palabras sencillas y un pequeño glosario.

**Privacidad:** con el modelo local, nada sale del móvil. Con un proveedor en la nube, el
texto se envía a ese proveedor según sus condiciones (los planes gratuitos pueden usarlo
para entrenar).

| Síntoma | Solución |
|---|---|
| La app se cierra al cargar el modelo | El modelo no cabe en la RAM: usa uno más pequeño o baja el contexto a 2048. |
| Muy lento (< 2 tokens/s) | Normal en móviles antiguos con modelos de 1,5B o más: prueba Qwen2.5 0.5B. |
| «No hay modelos disponibles» | Descarga un modelo local o añade la clave de algún proveedor. |
| Otra app no conecta con la API | Comprueba que la API está activa, la URL termina en `/v1` y la clave es el token actual. |
| «No se pudo abrir el puerto» | Otra app usa el 3001: cambia el puerto. |

#### Gemma 4 acelerado y con visión (1.7.0)

- **Modelo recomendado (★)**: Gemma 4 E4B (3,3 GB, 8 GB de RAM) o Gemma 4 E2B (2,3 GB) si el
  móvil tiene menos memoria. Van en el formato `.litertlm` del motor **LiteRT-LM** de Google.
- **Aceleración**: GPU en Google Tensor (Pixel 6 a 10) y Snapdragon 8 Gen (Adreno). En el
  Tensor G5/G6 aparece además una versión para la **NPU** (experimental). En *Ajustes* puedes
  forzar GPU, NPU o CPU; si el acelerador elegido falla, la app pasa al siguiente y lo anota en
  el registro. La pantalla IA muestra el chip detectado y el acelerador en uso.
- **Visión**: con Gemma 4 activo y «Añadir un resumen con IA», la app lee las imágenes sin
  texto alternativo (pone una descripción y el texto que contengan) y tiene en cuenta las
  imágenes en los resúmenes y en «Explicar capítulo». En **Probar › Adjuntar imagen** puedes
  preguntar sobre una foto o captura.
- **Razonamiento**: Gemma 4 piensa antes de responder con un tope de tokens; en «Probar» se
  muestra un extracto de ese razonamiento.

### 8.7 Navegador integrado: webs difíciles y webs con cuenta (1.3.0)

Sección **Navegador** de la pantalla principal:

| Opción | Para qué sirve |
|---|---|
| **Navegar e iniciar sesión…** | Abre un navegador visible con la dirección escrita. Inicia sesión en tu cuenta (suscripción, foro, intranet, curso…), acepta lo que pida o resuelve tú un captcha. Pulsa **Archivar esta** y vuelve con la dirección puesta: el archivado usa esa misma sesión (mismas cookies y mismo agente de usuario). La sesión se guarda aunque cierres la app. |
| Identificarse como | **Móvil** (por defecto), **Escritorio** (muchas webs dan más contenido o menos menús en la versión de ordenador) o **Personalizado** (escribe el User-Agent completo). Si inicias sesión, no lo cambies después: algunas webs atan la sesión al navegador. |
| Cerrar avisos de cookies… | Pulsa «Rechazar» (o «Aceptar» si no hay otra opción) en los avisos de cookies, quita las capas que tapan la página y devuelve el scroll bloqueado. Los menús de navegación (aunque floten sobre la página) se dejan siempre, porque de sus enlaces salen las demás páginas. |
| Desplegar contenido | Abre los bloques plegables, pulsa «Ver más / Cargar más» y sigue el scroll infinito (hasta 8 rondas). Más lento; desmárcalo en webs enormes. |
| Permitir cookies de terceros | Algunos inicios de sesión (con Google, Microsoft, etc. dentro de otra web) no funcionan sin ellas. |
| Espera extra (s) | Segundos adicionales tras cargar cada página, para webs que tardan en pintar el contenido. |
| Reintentos | Veces que se repite una página ante errores pasajeros (429 «demasiadas peticiones», 503, tiempo agotado), esperando cada vez más y respetando lo que pida el servidor. |

Además, el navegador ahora:

- espera unos segundos en las páginas de «Comprobando tu navegador…» que se resuelven
  solas; si la web pide un captcha, el registro lo indica y basta con abrirla en
  **Navegar e iniciar sesión**, resolverlo y volver a archivar;
- incluye el texto de los **iframes de la misma web** y de los **componentes web**
  (Shadow DOM) y recupera imágenes perezosas que solo tenían `data-src`;
- el motor **Estático** también usa las cookies de la sesión iniciada.

Menú **⋮ › Cerrar todas las sesiones web** borra cookies y datos del navegador integrado.

**Límites:** la app no salta muros de pago ni protecciones de contenido. Lo que esté
detrás de una suscripción solo se archiva si inicias sesión con **tu** cuenta, y el
contenido con DRM (vídeo protegido, libros cifrados) no se puede guardar. Algunos
proveedores (p. ej. Google) no permiten iniciar sesión dentro de apps; en ese caso usa
el inicio de sesión con correo y contraseña de la propia web si lo ofrece.

### 8.8 Avatar (1.9.0)

Como en Muse, un personaje lee en voz alta las respuestas de la IA, con la boca sincronizada
con la voz y gestos según lo que dice. Aparece en **Leer con IA** y en **Inteligencia artificial ›
Probar**; se configura en **Inteligencia artificial › Avatar › Mi avatar…** (o en el botón «Avatar…»).

- **Nuevo desde imagen…**: elige cualquier imagen (foto, dibujo, animal u objeto). Si tienes
  Gemma 4 activo, la IA del móvil dice qué es y dónde están la cara, los ojos y la boca; si no,
  se usa el detector de caras de Android. Si no hay cara, el objeto lleva ojos y boca de dibujo
  animado. **Colocar a mano**: toca un ojo, el otro y la boca para corregirlo.
- **Tres vistas**: solo voz, avatar junto a la conversación o pantalla completa (cara a cara, con
  subtítulos). Botones «Silenciar/Hablar» y «Pantalla completa» junto al avatar.
- **Voz**: las del motor de voz de Android (Ajustes › Sistema › Idioma › Salida de texto a voz;
  allí se descargan más voces). Velocidad y tono ajustables. Empieza a hablar en cuanto llega la
  primera frase de la respuesta.
- **Preguntar hablando**: en «Leer con IA», el botón 🎤 Hablar usa el reconocimiento de voz del
  móvil para escribir la pregunta y la envía.
- **Varios avatares, importar y exportar**: puedes tener varios y cambiar de uno a otro. «Exportar…»
  guarda un archivo `.wbavatar` (imagen, cara, voz y vista) que se importa en otro móvil o en la
  versión de escritorio.


### 8.9 Infinito Avatares en el móvil (1.10.0)

**Inteligencia artificial › Avatar › Mi avatar… › Crear y editar avatares animados (Infinito
Avatares)…** abre el editor dentro de la app (solo en móviles ARM de 64 bits, que son casi
todos). Los avatares que crees aparecen en la lista y se mueven mientras el avatar habla:
pensando mientras llega la respuesta, trabajando mientras la lee y celebrando al terminar.
«Exportar» del editor deja el `.zip` en **Descargas/WebBookArchiver**. «Importar…» de Mi avatar
acepta esos `.zip` y los de Infinito/Muse.

**IA para las poses** (botón del mismo nombre en Mi avatar):

- **Motor integrado** (stable-diffusion.cpp con SD-Turbo, Android 9 o superior): «Descargar
  SD-Turbo (2 GB)» una vez, mejor con wifi. Funciona sin internet, pero en el móvil cada pose
  tarda bastante (de medio minuto a varios minutos, según el móvil) y necesita unos 3 GB de RAM libres.
- **Tu servidor local**: la dirección de un sd-server o LocalAI de tu red (por ejemplo, el PC:
  `http://192.168.1.10:1234`). Es mucho más rápido si el PC tiene tarjeta gráfica.
- **FreeLLMAPI y Google AI Studio**: se usan los que tengas en **Inteligencia artificial ›
  Proveedores** (el proveedor «FreeLLMAPI (tu servidor)» y la clave de Google).
