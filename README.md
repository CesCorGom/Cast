# CastTodo

App Android para enviar a la TV videos de páginas web y archivos del celular. Usa el receptor estándar de Google Cast, así que no se instala nada en la TV.

## Compilar

**Con Android Studio:** abre esta carpeta, espera la sincronización y pulsa Run con el celular conectado.

**Sin computadora:** sube el proyecto a un repositorio de GitHub. La acción "APK" lo compila y deja el archivo en Actions > última ejecución > Artifacts.

Requiere Android 8 o superior.

## Usar

1. Celular y TV en la misma red Wi-Fi.
2. Abre una página, dale play al video y toca el botón de videos. Para un archivo del celular: menú > Abrir archivo.
3. Elige la TV.

Si tu TV reproduce HEVC o AV1, actívalo en el menú: evita conversiones.

## Cómo decide

| Video | Qué hace |
|---|---|
| MP4 con H.264 y AAC/MP3 estéreo; WebM con VP8/VP9 | Lo envía sin cambios |
| H.264 en MKV o AVI, o con audio DTS, AC3 o multicanal | Copia la imagen y convierte solo lo necesario |
| MPEG-2, DivX, VC-1, H.264 de 10 bits, HEVC sin soporte | Convierte a H.264, máximo 1080p |
| HLS (m3u8) de la web | Lo envía sin cambios; se puede forzar la conversión |

## Límites

- No funciona con DRM ni con sitios que ocultan el video (YouTube, Netflix). Tampoco detecta DASH (mpd).
- El video HDR convertido se ve con colores apagados: no hay mapeo de tonos.
- Los subtítulos externos pueden ser SRT o VTT. Los incluidos dentro del MKV no se envían.
- La conversión se guarda en la caché y puede ocupar tanto como el video.

## Código

- `core/`: servidor, decisión de códecs, HLS y subtítulos. Sin dependencias de Android.
- `CastPlayer`: análisis, conversión y control de la TV.
- `MainActivity`: navegador y controles. `StreamService`: segundo plano.

## Licencias

FFmpeg se usa con licencia LGPL 3.0. El paquete incluye OpenH264. Si publicas la app, revisa las condiciones de LGPL y las patentes de los códecs.
