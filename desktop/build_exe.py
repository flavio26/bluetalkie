"""BlueTalkie PC: compila el núcleo Java + la parte de escritorio, mete la interfaz web en el jar
y genera con jpackage una carpeta autocontenida (BlueTalkie.exe + Java recortado) y su zip.

    python desktop/build_exe.py            -> desktop/dist/BlueTalkie/BlueTalkie.exe y BlueTalkie-PC-<ver>.zip
    python desktop/build_exe.py --jar      -> solo desktop/build/input/BlueTalkie.jar (para pruebas)
"""
from pathlib import Path
import re, shutil, subprocess, sys, zipfile

ROOT = Path(__file__).resolve().parent.parent
DESK = ROOT / 'desktop'
TC = Path.home() / '.aki/tmp/mishi-toolchain'
JDK = next((TC / 'jdk').glob('*/bin/java.exe')).parent
PKG = ROOT / 'android/java/com/flavio26/bluetalkie'
CORE = ['Adpcm', 'Proto', 'Mesh', 'Mixer', 'RadioFx', 'Sfx', 'Versions', 'WifiBeacon', 'SocketLink', 'Subnet']
BUILD, DIST = DESK / 'build', DESK / 'dist'
VERSION = re.search(r'VERSION = "([^"]+)"', (DESK / 'java/com/flavio26/bluetalkie/DeskMain.java').read_text(encoding='utf-8')).group(1)


def run(*cmd):
    print('>', Path(cmd[0]).name, *cmd[1:4], '...')
    subprocess.run([str(c) for c in cmd], check=True)


def build_jar():
    if BUILD.exists(): shutil.rmtree(BUILD)
    classes, inp = BUILD / 'classes', BUILD / 'input'
    classes.mkdir(parents=True); inp.mkdir(parents=True)
    srcs = [PKG / f'{n}.java' for n in CORE] + sorted((DESK / 'java').rglob('*.java'))
    run(JDK / 'javac.exe', '-encoding', 'UTF-8', '--release', '17', '-Xlint:-options', '-d', classes, *srcs)
    www = classes / 'www'
    www.mkdir()
    shutil.copy2(ROOT / 'index.html', www / 'index.html')
    for d in ['css', 'src', 'img', 'icons']:
        if (ROOT / d).exists():
            shutil.copytree(ROOT / d, www / d, ignore=shutil.ignore_patterns('*.html', 'mock*.js', '*.md'))
    shutil.copytree(DESK / 'web', www / 'desk')
    (BUILD / 'manifest.txt').write_text('Main-Class: com.flavio26.bluetalkie.DeskMain\n', encoding='ascii')
    run(JDK / 'jar.exe', '--create', '--file', inp / 'BlueTalkie.jar', '--manifest', BUILD / 'manifest.txt', '-C', classes, '.')
    return inp / 'BlueTalkie.jar'


def make_ico():
    sys.path.insert(0, str(TC / 'python-libs'))
    from PIL import Image
    ico = BUILD / 'BlueTalkie.ico'
    Image.open(ROOT / 'icons/icon-512.png').convert('RGBA').save(ico, sizes=[(16, 16), (24, 24), (32, 32), (48, 48), (64, 64), (128, 128), (256, 256)])
    return ico


def build_exe():
    jar = build_jar()
    ico = make_ico()
    out = DIST / 'BlueTalkie'
    if out.exists(): shutil.rmtree(out)
    DIST.mkdir(exist_ok=True)
    run(JDK / 'jpackage.exe', '--type', 'app-image', '--name', 'BlueTalkie', '--dest', DIST,
        '--input', jar.parent, '--main-jar', jar.name, '--main-class', 'com.flavio26.bluetalkie.DeskMain',
        '--icon', ico, '--app-version', VERSION, '--vendor', 'flavio26',
        '--description', 'BlueTalkie PC - walkie-talkie por la red local',
        '--copyright', '(c) 2026 flavio26',
        '--add-modules', 'java.base,java.desktop,jdk.httpserver,jdk.crypto.ec,jdk.localedata',
        '--jlink-options', '--strip-debug --no-header-files --no-man-pages --compress=2 --include-locales=es,en',
        '--java-options', '-Dfile.encoding=UTF-8 -Xmx160m -XX:+UseSerialGC')
    (out / 'LEEME.txt').write_text(
        'BlueTalkie PC ' + VERSION + '\r\n\r\n'
        'Doble clic en BlueTalkie.exe (no hace falta instalar nada ni tener Java).\r\n'
        'La primera vez Windows pregunta por el cortafuegos: marca "Redes privadas" y pulsa Permitir.\r\n'
        'El PC tiene que estar en la misma Wi-Fi o red que los móviles (vale la zona Wi-Fi de un móvil).\r\n'
        'Hablar: mantener la barra espaciadora o el botón PTT. Micrófono y altavoces: los predeterminados de Windows.\r\n'
        'Ajustes y registro: %APPDATA%\\BlueTalkie\r\n', encoding='utf-8')
    z = DIST / f'BlueTalkie-PC-{VERSION}.zip'
    if z.exists(): z.unlink()
    with zipfile.ZipFile(z, 'w', zipfile.ZIP_DEFLATED, compresslevel=9) as zf:
        for f in sorted(out.rglob('*')):
            if f.is_file(): zf.write(f, Path('BlueTalkie') / f.relative_to(out))
    size = sum(f.stat().st_size for f in out.rglob('*') if f.is_file())
    print(f'OK {out / "BlueTalkie.exe"}  carpeta {size / 1048576:.1f} MB  zip {z.stat().st_size / 1048576:.1f} MB')


if __name__ == '__main__':
    if '--jar' in sys.argv: print('OK', build_jar())
    else: build_exe()
