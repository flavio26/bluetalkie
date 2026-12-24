"""Compila el núcleo Java puro + CoreTest con el JDK y lo ejecuta (sin Android)."""
from pathlib import Path
import subprocess, shutil, sys
ROOT = Path(__file__).resolve().parent.parent
TC = Path.home() / '.aki/tmp/mishi-toolchain'
jdk = next((TC / 'jdk').glob('*/bin/java.exe')).parent
pkg = ROOT / 'android/java/com/flavio26/bluetalkie'
core = [pkg / f'{n}.java' for n in ('Adpcm', 'Proto', 'Mesh', 'Mixer', 'RadioFx', 'Sfx')]
out = ROOT / 'tests/build'
if out.exists(): shutil.rmtree(out)
out.mkdir(parents=True)
subprocess.run([str(jdk / 'javac.exe'), '-encoding', 'UTF-8', '-d', str(out), *map(str, core), str(ROOT / 'tests/java/CoreTest.java')], check=True)
r = subprocess.run([str(jdk / 'java.exe'), '-Dfile.encoding=UTF-8', '-Dstdout.encoding=UTF-8', '-cp', str(out), 'CoreTest'])
shutil.rmtree(out)
sys.exit(r.returncode)
