# BlueTalkie

Walkie-talkie por Bluetooth o Wi-Fi local para Android. Sin Internet ni cuentas: los móviles cercanos (o en la misma Wi-Fi) con BlueTalkie se encuentran con el radar, se conectan y todos los del mismo canal se oyen entre sí.

![Walkie](docs/rx.png)

## Funciones
- Interfaz de walkie realista: antena, ruedas de volumen y canal, LED TX/RX, pantalla LCD de 7 segmentos, PTT grande con bloqueo.
- Radar de walkies cercanos con distancia aproximada y canal; conectar con uno o con todos los del canal.
- Malla: cada móvil reenvía la voz a los demás (hasta 8 saltos), así se oyen también los que no están conectados directamente.
- 16 canales, 10 colores de carcasa, indicativo (tu nombre), tecla CALL, sonido de radio y pitido roger opcionales, vibración.
- Voz por la misma Wi-Fi (router o zona Wi-Fi de un móvil) sin Internet: más alcance y calidad; si un compañero está por Wi-Fi y Bluetooth, se usa la Wi-Fi.
- Aviso de actualización: busca versiones nuevas en GitHub (por Wi-Fi o datos), descarga, comprueba la huella SHA-256 e instala.
- Funciona con la pantalla apagada (servicio en primer plano).

## Requisitos
- Android 10 o superior con Bluetooth LE. Alcance típico 10–40 m por salto.
- Permisos: Bluetooth (dispositivos cercanos) y micrófono; instalar apps desconocidas solo para actualizar.
- Wi-Fi: las redes de empresa o de invitados suelen aislar los móviles entre sí; en ese caso usa la zona Wi-Fi de un móvil o el Bluetooth.

## Versión de PC (Windows)

`BlueTalkie.exe` habla con los móviles **solo por la Wi-Fi/red local** (sin Bluetooth) y sale en su radar con la etiqueta Wi-Fi.

- Descarga el zip de la release `pc-v1.0.0`, descomprímelo y abre `BlueTalkie.exe`. No necesita instalación ni Java.
- Hablar: mantener pulsada la **barra espaciadora** o el botón con el ratón.
- La primera vez Windows pide permiso al cortafuegos: marca **Redes privadas**.
- PC y móviles tienen que estar en la misma red (router o zona Wi-Fi de un móvil).
- Compilar: `python desktop/build_exe.py` (JDK 17 con jpackage).

## Técnica
- Descubrimiento por anuncio BLE; enlace L2CAP CoC (respaldo RFCOMM para móviles emparejados).
- Wi-Fi: anuncio UDP broadcast (puerto 47042) cada 2 s y enlace TCP (47043) a la misma malla.
- Voz IMA ADPCM a 16 kHz en bloques de 40 ms (64 kbit/s), cola anti-cortes por emisor.
- Interfaz en WebView (`index.html`, `css/`, `src/`), núcleo en Java (`android/java/`).

## Compilar
```
python tests/run_java_tests.py
python android/build_apk.py
```
