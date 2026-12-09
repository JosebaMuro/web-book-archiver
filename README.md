# Web Book Archiver

Herramienta (Python para escritorio, Kotlin para Android) para rastrear sitios web modernos o clásicos (SSR, SPA,
JavaScript dinámico), eliminar publicidad y ruido visual, descargar
imágenes/audio/vídeo y compilar el resultado en **EPUB** y **PDF** para lectura
offline.

## Inicio rápido

Con un paquete ya compilado (`.msi`, `.exe`, `.deb`, `.AppImage`, `.run`):

```bash
web-book-archiver --install-browser     # una vez, para webs con JavaScript
web-book-archiver https://ejemplo.com -n 20
```

Desde el código fuente (Python 3.10+):

```bash
./scripts/install.sh            # Windows: scripts\install.bat
source .venv/bin/activate
python main.py https://ejemplo.com -n 20
```

Pruebas: `pip install -r requirements-dev.txt && python -m pytest -q`

**Android:** instala `web-book-archiver-1.6.0-android.apk` (Android 8.0+), con IA local, API FreeLLMAPI integrada y lectura con IA. Código en
[`android/`](android/), compilación con `android/tools/build_apk.sh`.

## Documentación

- [Manual de usuario](docs/MANUAL_USUARIO.md)
- [Documentación técnica](docs/DOCUMENTACION_TECNICA.md) (arquitectura, pruebas, empaquetado)
