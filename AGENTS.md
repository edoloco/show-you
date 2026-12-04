# Show You — guía para IAs (y personas) que trabajan en este repositorio

Responde y comenta siempre **en español** (el dueño escribe en español, a menudo desde el teléfono).
Actualiza este archivo con cada cambio que mueva piezas.

## Qué es

Un "OBS para Android": estudio de transmisión en vivo repartido en **dos teléfonos que funcionan como uno**
(sistema ChronOS, como DUAL Draw, DUAL Motion y Pixi Duo), o en un solo teléfono.

| Papel | Pref `role` | Qué hace |
|---|---|---|
| **Principal** (arriba, acostado) | `main` | El **motor**: cámaras, compositor OpenGL, codificadores, RTMP, MP4. Monitora grande (programa; con modo estudio, vista previa ⇄ programa). Barra de abajo: escenas como fichas + Grabar + Transmitir. ⊞ abre el panel encima (si no hay extendido). |
| **Extendido** (abajo, acostado) | `panel` | Panel de control (Escenas, Fuentes, Mezclador, Controles + miniatura del programa). Presta su cámara al principal. |
| **Un solo teléfono** (parado) | `solo` | Motor + panel: arriba la monitora, abajo pestañas. Sin conexión. |

## Reglas que no se rompen

1. **Paquete `cl.showyou`**: no cambiarlo.
2. **Java, sin AndroidX ni librerías externas** (el RTMP también es propio). `minSdk 28`, `targetSdk 34`, AGP 8.5.2.
3. **Cada envío a `main` compila y publica** `ShowYou.apk` en Releases (`.github/workflows/build.yml`).
   Cambios solo en `.md` no publican.
4. La llave `app/debug.keystore` es fija (la misma de ChronOS / DUAL Motion).
5. Textos para el usuario en español de Chile, cortos. Comentarios del código en español.
6. El actualizador lee Releases por la API pública de GitHub: si el repositorio es privado, "Buscar
   actualización" no encuentra versiones (hay que instalar a mano o hacer público el repo).

## Mapa del código (`app/src/main/java/cl/showyou/`)

- `ShowActivity` — elige el papel, arma las pantallas (barra de arriba, monitoras, paneles), diálogos
  (propiedades de fuente, ajustes de transmisión, transición, menú), permisos, captura de pantalla, imágenes.
  Las órdenes salen por `op()`: en el motor van a `Control.op`; en el panel viajan como `syOp`.
- `Studio` — la colección de escenas en JSON (`files/estudio.json`): `scenes[{id,name,items[]}]`, `cur` (al
  aire), `edit` (en edición / vista previa), `sel` (fuente elegida), `studio`, `trans {type: cut|fade|slide, ms}`,
  `audio {mic|app: {vol 0–2, mute}}`, `out {w,h,fps,kbps,akbps}`, `stream {svc,url,key}`.
  Fuente (`item`): `kind` cam|rcam|screen|img|text|color, `src` (id de cámara), rectángulo `x,y,w,h` en
  fracciones del lienzo (y hacia abajo), `vis`, `fit` cover|contain|stretch, `rot` (0/90/180/270), `mirror`,
  `alpha`, `zoom`, `torch`, `text`, `fg`, `bg`, `color`, `img` (archivo en `files/imagenes`).
  El último del arreglo `items` se dibuja encima (la lista del panel lo muestra primero, como OBS).
  `apply(op)`: `sceneAdd/Del/Ren/Dup/Move`, `pick` (en modo estudio → vista previa; si no → al aire), `take`,
  `studio`, `trans`, `itemAdd/Set/Del/Move`, `sel`, `audio`, `out`, `stream`. `snap()` da una foto inmutable
  para el hilo del motor.
- `Control` — lado del motor sin depender de la pantalla: aplica órdenes, guarda, manda `syState` (estudio
  completo) y cada 0,5 s `syStat` (estado: en vivo, kbps, fps, perdidos, REC, vúmetros). Atiende `syOp`, `syCmd`
  (`live`, `stopLive`, `rec`, `stopRec`, `stopScreen`), `syImg` (imagen en base64 + orden), `syHello`, `syCams`,
  `syPanel {on}` (el panel está a la vista → mandar miniaturas).
- `Engine` — el motor (singleton, hilo `sy-motor` con EGL/GL ES 2). Cada cuadro: actualiza texturas de fuentes,
  dibuja la escena al aire en un FBO del tamaño de salida, mezcla la transición (fundido / deslizar), dibuja la
  vista previa si hay modo estudio, y pinta: superficie del codificador (con `eglPresentationTimeANDROID`),
  monitoras (`addDisplay(surface, PROGRAM|PREVIEW)`, con el marco naranjo de la fuente elegida) y una
  miniatura JPEG cada 300 ms para el panel (`syThumb`).
  Fuentes (`Src`): `CamSrc` (Camera2 → SurfaceTexture; ya viene derecha para el teléfono parado y se compensa
  la rotación de la pantalla con `devRot`; si falla —el teléfono no abre tantas cámaras— reintenta cada 2 s),
  `RemoteSrc` (cámara del otro teléfono), `ScreenSrc` (MediaProjection → VirtualDisplay), `ImageSrc`,
  `TextSrc` (texto dibujado en Bitmap, se rehace si cambia `look`), color (relleno). Solo se abren las fuentes
  de las escenas que se dibujan; se sueltan a los ~1,5 s sin uso. Sin pantalla a la vista y sin salidas, suelta
  todo (`setUiActive`).
  Matriz de textura por fuente: `base` (SurfaceTexture × FLIP, o identidad para Bitmap) × afín del rectángulo
  (recorte de cubrir, espejo, giro). Convención: (u, v) con v = 0 arriba.
- `Gl` — EGL (configuración grabable), programas OES / 2D / color con alfa premultiplicado, FBO, rectángulos.
- `Cams` — lista de cámaras (nombres en español), tamaño de salida más parecido, `Open` (sesión Camera2 hacia una
  superficie; `tune(zoom, linterna)`).
- `Encoder` — H.264 (superficie de entrada, CBR, clave cada 2 s) + AAC 44,1 kHz estéreo; varios `Sink`
  reciben lo mismo. Se crea al empezar la primera salida y se suelta al terminar la última.
- `AudioIn` — mezclador: micrófono (CAMCORDER) + audio del teléfono (`AudioPlaybackCapture`, con la captura de
  pantalla, Android 10+); volumen 0–200 % y silencio por canal; picos para los vúmetros.
- `Rtmp` — cliente RTMP/RTMPS propio: saludo simple, `connect`, `releaseStream`, `FCPublish`, `createStream`,
  `publish`, `@setDataFrame onMetaData`, cabeceras AVC/AAC y paquetes FLV (H.264 AVCC, AAC crudo). Responde
  pings y acuses. Reconecta solo (2, 4, 6… hasta 10 s). Si la cola pasa de ~3 s de video, bota cuadros no clave
  hasta el siguiente clave (perdidos).
- `Mp4` — MediaMuxer a Películas › Show You (MediaStore; Android 9: archivo + permiso). Empieza en un clave.
- `RemoteCam` — cámara prestada: `Sender` (extendido: Camera2 → H.264 → TCP 47852, ficha JSON con tamaño,
  orientación del sensor y del teléfono) y `Receiver` (motor: TCP → decodificador → SurfaceTexture). El motor
  pide `syLend {cam}` / `syLendOff` según lo que dibuja; el zoom/linterna van con `syTune`.
- `MonitorView` — SurfaceView registrada en el motor; tocar elige, arrastrar mueve (se pega a bordes y centro),
  dos dedos escalan, doble toque = pantalla completa / volver. Solo en la monitora que muestra la escena en
  edición (programa sin modo estudio; vista previa con modo estudio).
- `Net` — conexión TCP por WiFi (puerto 47850) con anuncio UDP (47851), una línea JSON por mensaje; el
  extendido espera y se anuncia, el principal se conecta (o IP a mano).
- `LinkService` — servicio en primer plano (tipos: dispositivo conectado + cámara + micrófono, y proyección
  cuando se captura la pantalla). Dueño de `Net` (no en solo). Atiende `syShow` (traer el panel), `syUpdate`,
  `syLend/syLendOff/syTune`, `syQuit`; en el principal pasa a `Control` lo que es para el motor.
- `Updater` — Releases de `edoloco/show-you`, descarga `ShowYou.apk`, `PackageInstaller`; "Actualizar los dos".
- `Crash` — guarda el último error y lo muestra al abrir con "Copiar detalle".
- `Ui` — colores, cristal, panel naranja, botones, vúmetro, cerrar rojo.

## Modo juego

El juego va en el principal (arriba) y los controles en el extendido (abajo). `🎮 Modo juego` (Controles o ☰,
en cualquiera de los dos) → `syCmd game` → el principal abre la pantalla con el extra `game`, pide la captura
si falta y se va detrás (`moveTaskToBack`). Al empezar la captura, `Control.screenStarted` pone la fuente
"Pantalla (juego)" de fondo en la escena al aire y manda a una esquina la cámara que estaba a pantalla completa.
El motor no se duerme si el panel mira (`wantThumbs`) o si hay captura (`Engine.idle()`). La captura cambia de
forma cuando el juego gira la pantalla (`DisplayListener` → `VirtualDisplay.resize`).

## Mensajes entre teléfonos (`t`)

Panel → principal: `syOp {op}`, `syCmd {c}` (`live`, `stopLive`, `rec`, `stopRec`, `stopScreen`, `game`), `syImg {name, d, op}`, `syHello`, `syCams {cams}`, `syPanel {on}`, `syQuit`.
Principal → panel: `syState {s}`, `syStat {s}`, `syThumb {d}`, `syCams {cams}`, `syMsg {msg}`, `syShow`,
`syLend {cam}`, `syLendOff`, `syTune {zoom, torch}`, `syUpdate`, `syQuit`.

## Etapas

1. ✅ Base: papeles, escenas y fuentes, compositor GL, transiciones, monitora táctil, modo estudio,
   mezclador, RTMP/RTMPS, grabación MP4, cámara prestada, captura de pantalla y su audio.
2. Pendiente: filtros (croma/pantalla verde, corrección de color, recorte), más transiciones, atajos,
   segunda salida simultánea (por ejemplo YouTube + Twitch), estadísticas de red, chat en pantalla,
   micrófono del otro teléfono, guardar/abrir colecciones de escenas.

## Chequeo rápido sin Gradle

`javac --release 17 -cp android.jar -d /tmp/out app/src/main/java/cl/showyou/*.java` (android.jar de API 34;
el código no usa `R`).
