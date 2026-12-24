"""Compila BlueTalkie en una APK firmada (JDK 17 + Android Build Tools, sin Gradle).
Uso: python android/build_apk.py   ->  android/dist/BlueTalkie-<version>.apk
Copia index.html, css/, img/ y src/ como assets/www dentro de la APK."""
from pathlib import Path
import os, subprocess, zipfile, hashlib, shutil, re, secrets, sys

HERE = Path(__file__).resolve().parent
GAME = HERE.parent
BUILD, DIST = HERE / 'build', HERE / 'dist'
TC = Path.home() / '.aki/tmp/mishi-toolchain'
jdk = next((TC / 'jdk').glob('*/bin/java.exe')).parent
tools = next((TC / 'tools').rglob('aapt2.exe')).parent
android = next((TC / 'platform').rglob('android.jar'))
priv = Path.home() / '.aki/private/bluetalkie'; priv.mkdir(parents=True, exist_ok=True)
key, pwf = priv / 'release.jks', priv / 'store-password.txt'
if not pwf.exists(): pwf.write_text(secrets.token_urlsafe(32), encoding='utf-8')
env = os.environ.copy(); env['PC_PASS'] = pwf.read_text(encoding='utf-8').strip()
def run(*a): subprocess.run([str(x) for x in a], check=True, env=env)
if not key.exists():
    run(jdk / 'keytool.exe', '-genkeypair', '-keystore', key, '-alias', 'bluetalkie', '-keyalg', 'RSA', '-keysize', '3072',
        '-validity', '10000', '-storepass:env', 'PC_PASS', '-keypass:env', 'PC_PASS', '-dname', 'CN=BlueTalkie, O=flavio26', '-noprompt')
if BUILD.exists(): shutil.rmtree(BUILD)
for p in [BUILD / 'classes', BUILD / 'dex', BUILD / 'gen', BUILD / 'assets/www', DIST]: p.mkdir(parents=True, exist_ok=True)
www = BUILD / 'assets/www'
shutil.copy2(GAME / 'index.html', www / 'index.html')
for d in ['src', 'css', 'img']:
    if (GAME / d).exists(): shutil.copytree(GAME / d, www / d, ignore=shutil.ignore_patterns('*.html', 'mock*.js'))
run(tools / 'aapt2.exe', 'compile', '--dir', HERE / 'res', '-o', BUILD / 'res.zip')
run(tools / 'aapt2.exe', 'link', '-o', BUILD / 'base.apk', '-I', android, '--manifest', HERE / 'AndroidManifest.xml',
    '--java', BUILD / 'gen', '-A', BUILD / 'assets', '--min-sdk-version', '29', '--target-sdk-version', '35', BUILD / 'res.zip')
srcs = list((HERE / 'java').rglob('*.java')) + list((BUILD / 'gen').rglob('*.java'))
run(jdk / 'javac.exe', '-encoding', 'UTF-8', '-source', '8', '-target', '8', '-Xlint:-options', '-bootclasspath', android, '-d', BUILD / 'classes', *srcs)
run(jdk / 'java.exe', '-cp', tools / 'lib/d8.jar', 'com.android.tools.r8.D8', '--release', '--min-api', '29', '--lib', android,
    '--output', BUILD / 'dex', *list((BUILD / 'classes').rglob('*.class')))
with zipfile.ZipFile(BUILD / 'base.apk', 'a', zipfile.ZIP_DEFLATED) as z:
    for d in (BUILD / 'dex').glob('*.dex'): z.write(d, d.name)
run(tools / 'zipalign.exe', '-f', '4', BUILD / 'base.apk', BUILD / 'aligned.apk')
ver = re.search(r'versionName="([^"]+)"', (HERE / 'AndroidManifest.xml').read_text(encoding='utf-8')).group(1)
out = DIST / f'BlueTalkie-{ver}.apk'
run(jdk / 'java.exe', '-jar', tools / 'lib/apksigner.jar', 'sign', '--ks', key, '--ks-key-alias', 'bluetalkie',
    '--ks-pass', 'env:PC_PASS', '--key-pass', 'env:PC_PASS', '--out', out, BUILD / 'aligned.apk')
run(jdk / 'java.exe', '-jar', tools / 'lib/apksigner.jar', 'verify', out)
sha = hashlib.sha256(out.read_bytes()).hexdigest()
(DIST / 'SHA256SUMS.txt').write_text(f'{sha}  {out.name}\n', encoding='utf-8')
print('APK', out, out.stat().st_size, 'bytes sha256', sha)
