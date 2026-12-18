"""Check installable debug and distribution release boundaries without touching any device."""
import hashlib
import os
import re
import subprocess
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
sdk = os.environ.get('ANDROID_HOME') or os.environ.get('ANDROID_SDK_ROOT')
if not sdk:
    props = (ROOT / 'local.properties').read_text().splitlines()
    sdk = next(line.partition('=')[2] for line in props if line.startswith('sdk.dir='))
tools = max((p for p in (Path(sdk) / 'build-tools').iterdir() if re.fullmatch(r'\d+(\.\d+)+', p.name)),
            key=lambda p: tuple(map(int, p.name.split('.'))))
for variant, filename in [('debug', 'app-debug.apk'), ('release', 'app-release-unsigned.apk')]:
    apk = ROOT / 'app/build/outputs/apk' / variant / filename
    info = subprocess.check_output([tools/'aapt', 'dump', 'badging', apk], text=True)
    manifest = subprocess.check_output([tools/'aapt', 'dump', 'xmltree', apk, 'AndroidManifest.xml'], text=True)
    if "package: name='cn.yuegou.app'" not in info or "sdkVersion:'26'" not in info:
        raise SystemExit(f'{variant}: unexpected package/minSdk')
    if "versionName='2.1.1'" not in info or "versionCode='6'" not in info:
        raise SystemExit(f'{variant}: expected v2.1.1 (6)')
    if "android.permission.INTERNET" not in manifest:
        raise SystemExit(f'{variant}: missing offline fetching capability')
    if any('android.permission.' + p in manifest for p in
           ['MANAGE_EXTERNAL_STORAGE', 'WRITE_EXTERNAL_STORAGE', 'READ_EXTERNAL_STORAGE', 'READ_MEDIA_']):
        raise SystemExit(f'{variant}: unexpected storage permission')
    for provider in ['AcceptanceDocumentsProvider', 'FixtureProvider']:
        if (provider in manifest) != (variant == 'debug'):
            raise SystemExit(f'{variant}: incorrect {provider} boundary')
    if variant == 'debug':
        subprocess.run([tools/'apksigner', 'verify', '--min-sdk-version', '26', apk], check=True)
    print(variant, apk.relative_to(ROOT), apk.stat().st_size, 'bytes', 'sha256='+hashlib.sha256(apk.read_bytes()).hexdigest())
