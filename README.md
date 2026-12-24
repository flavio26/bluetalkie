# BlueTalkie

Walkie-talkie por Bluetooth para Android. Sin Internet ni cuentas: los móviles cercanos con BlueTalkie se encuentran con el radar, se conectan y todos los del mismo canal se oyen entre sí.

![Walkie](docs/rx.png)

## Funciones
- Interfaz de walkie realista: antena, ruedas de volumen y canal, LED TX/RX, pantalla LCD de 7 segmentos, PTT grande con bloqueo.
- Radar de walkies cercanos con distancia aproximada y canal; conectar con uno o con todos los del canal.
- Malla: cada móvil reenvía la voz a los demás (hasta 8 saltos), así se oyen también los que no están conectados directamente.
- 16 canales, 10 colores de carcasa, indicativo (tu nombre), tecla CALL, sonido de radio y pitido roger opcionales, vibración.
- Funciona con la pantalla apagada (servicio en primer plano).

## Requisitos
- Android 10 o superior con Bluetooth LE. Alcance típico 10–40 m por salto.
- Permisos: Bluetooth (dispositivos cercanos) y micrófono.

## Técnica
- Descubrimiento por anuncio BLE; enlace L2CAP CoC (respaldo RFCOMM para móviles emparejados).
- Voz IMA ADPCM a 16 kHz en bloques de 40 ms (64 kbit/s), cola anti-cortes por emisor.
- Interfaz en WebView (`index.html`, `css/`, `src/`), núcleo en Java (`android/java/`).

## Compilar
```
python tests/run_java_tests.py
python android/build_apk.py
```
