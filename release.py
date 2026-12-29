#!/usr/bin/env python3
"""Validate already-built APKs. Only --tag creates a local release tag. Never pushes."""
import argparse
import hashlib
import os
from pathlib import Path
import re
import subprocess
import tempfile
import xml.etree.ElementTree as ET
import zipfile

ROOT = Path(__file__).resolve().parent
OUT = ROOT / 'build'
REPO = 'MikhailXiaomaikou/VPS-connection-for-andrioid'
# SHA-256 of the certificate on devices that installed the original APK.
SIGNER = '152d481687f25b43de0820b63a6d757e65489f7cf58658c8d1a0b3b511c2b7ef'
ABIS = ('arm64-v8a', 'x86_64')
ANDROID = '{http://schemas.android.com/apk/res/android}'
SDK = Path(os.getenv('ANDROID_HOME') or os.getenv('ANDROID_SDK_ROOT') or '/missing-sdk')
BT = Path(os.getenv('BUILD_TOOLS', SDK / 'build-tools/35.0.0'))


def run(*args, env=None):
    return subprocess.check_output(args, text=True, cwd=ROOT, env=env).strip()


def require(ok, message):
    if not ok:
        raise SystemExit(message)


def verify(apk, code, name, abi):
    signature = run('java', '-jar', BT / 'lib/apksigner.jar', 'verify', '--print-certs', apk)
    digests = re.findall(r'^Signer #\d+ certificate SHA-256 digest: ([0-9a-f]+)$', signature, re.M)
    require(digests == [SIGNER], f'{apk.name} 签名与旧版不同，请使用原签名密钥。')
    badging = run(BT / 'aapt2', 'dump', 'badging', apk)
    expected = f"package: name='dev.vpslink' versionCode='{code}' versionName='{name}' "
    require(badging.startswith(expected), f'{apk.name} 包名或版本与清单不同。')
    require(f"native-code: '{abi}'" in badging.splitlines(), f'{apk.name} 架构不匹配。')
    with zipfile.ZipFile(apk) as package:
        require(f'lib/{abi}/liblink.so' in package.namelist(), '缺少 VPN 内核。')
        require(package.testzip() is None, '安装包损坏。')
    require(0 < apk.stat().st_size <= 100 * 1024 * 1024, '安装包大小超限。')
    return hashlib.sha256(apk.read_bytes()).hexdigest()


def source_index():
    lines = [
        '# 依赖源码', '',
        'Android 工程、Go 内核、构建脚本及许可见本标签根目录。'
        '下列链接指向构建所用的依赖源码。Go 校验值和版本固定在 core/go.sum 中。',
        '',
        '- [SnakeYAML 2.3 源码](https://repo.maven.apache.org/maven2/org/yaml/snakeyaml/2.3/snakeyaml-2.3-sources.jar)',
    ]
    for entry in (ROOT / 'core/go.sum').read_text().splitlines():
        path, version, _ = entry.split()
        if version.endswith('/go.mod'):
            continue
        escaped = re.sub('[A-Z]', lambda match: '!' + match[0].lower(), path)
        lines.append(f'- [{path} {version}](https://proxy.golang.org/{escaped}/@v/{version}.zip)')
    return '\n'.join(lines) + '\n'


def tag_build(tag, files, feed):
    require(not run('git', 'status', '--porcelain'), '请先提交源码和 updates.txt。')
    require(run('git', 'show', 'HEAD:updates.txt') == feed.strip(), '请先提交对应版本的 updates.txt。')
    require(not run('git', 'tag', '--list', tag), f'{tag} 已存在，不能重复发布。')
    # Use an isolated index. The tag has the full source tree plus the release artifacts.
    # No APK or untracked file can enter main via this step.
    parent = run('git', 'rev-parse', 'HEAD')
    with tempfile.TemporaryDirectory(dir=OUT) as tmp:
        env = dict(os.environ, GIT_INDEX_FILE=str(Path(tmp) / 'index'))
        run('git', 'read-tree', parent, env=env)
        for file in files:
            oid = run('git', 'hash-object', '-w', '--', file)
            run('git', 'update-index', '--add', '--cacheinfo', f'100644,{oid},dist/{file.name}', env=env)
        tree = run('git', 'write-tree', env=env)
    commit = run('git', 'commit-tree', tree, '-p', parent, '-m', f'Package signed Android builds for {tag}')
    run('git', 'tag', tag, commit)
    print(f'已创建本地标签 {tag}，尚未推送。')


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--tag', action='store_true', help='create a local tag after committing updates.txt')
    args = parser.parse_args()
    manifest = ET.parse(ROOT / 'app/src/main/AndroidManifest.xml').getroot()
    name = manifest.attrib[ANDROID + 'versionName']
    code = manifest.attrib[ANDROID + 'versionCode']
    require(re.fullmatch(r'[0-9]{1,6}(\.[0-9]{1,6}){1,2}', name), '版本名格式不正确。')
    require(re.fullmatch(r'[1-9][0-9]{0,8}', code), '版本号格式不正确。')
    tag = f'v{name}'
    feed = f'{code} {name} tag\n'
    notes = [f'云渡 {name} 适用于 Android 9 及以上版本。', '']
    files = []
    for abi in ABIS:
        apk = OUT / f'VPSLink-{abi}.apk'
        sha = verify(apk, code, name, abi)
        feed += f'{abi} {apk.stat().st_size} {sha}\n'
        description = '安卓手机 · ARM64' if abi == 'arm64-v8a' else '模拟器 · x86_64'
        url = f'https://raw.githubusercontent.com/{REPO}/refs/tags/{tag}/dist/{apk.name}'
        notes += [f'- [下载{description}]({url})', f'  SHA-256 `{sha}`']
        files.append(apk)
    previous = ROOT / 'updates.txt'
    if previous.exists() and previous.read_text() != feed:
        require(int(previous.read_text().split()[0]) < int(code), '请先增加 versionCode。')
    notes += ['', '首次从旧版本升级请下载对应的 APK 直接覆盖安装，之后可在首页「版本更新」检查新版。',
              '本包沿用初版的本地测试签名。请勿公开订阅链接或节点。', '',
              f'[项目源码](https://github.com/{REPO}/tree/{tag}) · '
              f'[依赖源码](https://github.com/{REPO}/blob/{tag}/dist/SOURCES.md)']
    (OUT / 'updates.txt').write_text(feed, encoding='ascii')
    (OUT / 'release-notes.md').write_text('\n'.join(notes) + '\n', encoding='utf-8')
    sources = OUT / 'SOURCES.md'
    sources.write_text(source_index(), encoding='utf-8')
    print(feed, end='')
    if args.tag:
        tag_build(tag, files + [sources], feed)


if __name__ == '__main__':
    main()
