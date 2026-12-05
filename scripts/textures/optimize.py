#!/usr/bin/env python3
"""Incremental, pixel-exact PNG/APNG optimization for the main-branch workflow."""

import argparse
from array import array
from concurrent.futures import ProcessPoolExecutor, as_completed
import hashlib
import json
import os
from pathlib import Path
import struct
import subprocess
import tempfile
import zlib


MANIFEST = Path('.github/texture-optimization.json')
SIGNATURE = b'\x89PNG\r\n\x1a\n'
ENCODING_CHUNKS = {b'IHDR', b'PLTE', b'tRNS', b'IDAT', b'IEND', b'fdAT'}


def sha256(data):
    return hashlib.sha256(data).hexdigest()


def recipe():
    directory = Path(__file__).resolve().parent
    # Ignore platform checkout line endings; changing the algorithm/deps retries all files.
    return sha256(''.join((directory / name).read_text(encoding='utf-8')
                          for name in ('optimize.py', 'requirements.txt')).encode())


def inventory(root):
    tracked = subprocess.check_output(['git', '-C', str(root), 'ls-files', '-z'])
    files = {}
    for name in tracked.decode('utf-8').split('\0'):
        if Path(name).suffix.lower() not in {'.png', '.apng'}:
            continue
        path = root / name
        if path.is_symlink():
            raise ValueError(f'Refusing to optimize symlink: {name}')
        if path.is_file():
            files[name] = sha256(path.read_bytes())
    manifest_path = root / MANIFEST
    records = {}
    if manifest_path.exists():
        manifest = json.loads(manifest_path.read_text(encoding='utf-8'))
        if manifest.get('version') == 1 and manifest.get('recipe') == recipe():
            records = manifest['files']
    pending = [name for name, digest in files.items()
               if records.get(name, {}).get('sha256') != digest]
    return files, records, pending


def chunks(data):
    import png
    return list(png.Reader(bytes=data).chunks())


def pack_chunk(kind, data):
    return (struct.pack('>I', len(data)) + kind + data
            + struct.pack('>I', zlib.crc32(kind + data)))


def pixel_digest(data):
    import png
    width, height, rows, info = png.Reader(bytes=data).asRGBA()
    maximum = (1 << info['bitdepth']) - 1
    digest = hashlib.sha256()
    for row in rows:
        # Compare exact RGBA at 16-bit precision, including RGB behind alpha=0.
        digest.update(array('H', (value * 65535 // maximum for value in row)).tobytes())
    return width, height, digest.hexdigest()


def snapshot(data):
    parsed = chunks(data)
    # All non-encoding metadata is retained, including color profiles/gamma/text.
    # APNG sequence numbers may change with chunk splitting; frame controls may not.
    metadata = sorted((kind, payload[4:] if kind == b'fcTL' else payload)
                      for kind, payload in parsed if kind not in ENCODING_CHUNKS)
    controls = [payload[4:] for kind, payload in parsed if kind == b'fcTL']
    frames = [pixel_digest(data)]  # Default image, whether animated or a fallback.
    header = parsed[0][1]
    palette = [(kind, payload) for kind, payload in parsed if kind in {b'PLTE', b'tRNS'}]
    frame_header = None
    frame_data = []

    def finish_frame():
        if frame_data:
            standalone = SIGNATURE + pack_chunk(b'IHDR', frame_header)
            standalone += b''.join(pack_chunk(k, p) for k, p in palette)
            standalone += pack_chunk(b'IDAT', b''.join(frame_data)) + pack_chunk(b'IEND', b'')
            frames.append(pixel_digest(standalone))

    for kind, payload in parsed:
        if kind == b'fcTL':
            finish_frame()
            frame_data = []
            frame_header = payload[4:12] + header[8:]
        elif kind == b'fdAT':
            if frame_header is None:
                raise ValueError('APNG frame data without frame control')
            frame_data.append(payload[4:])
    finish_frame()
    return metadata, controls, frames


def optimize_file(task):
    root, name, oxipng = task
    path = Path(root) / name
    original = path.read_bytes()
    reference = snapshot(original)
    parsed = chunks(original)
    animated = any(kind == b'acTL' for kind, _ in parsed)
    keep = sorted({kind.decode('ascii') for kind, _ in parsed
                   if kind not in ENCODING_CHUNKS or kind == b'fdAT'})
    best, winner = original, 'original'

    def consider(candidate, label):
        nonlocal best, winner
        if snapshot(candidate) != reference:
            raise ValueError(f'{label} changed pixels, animation or metadata: {name}')
        if len(candidate) < len(best):
            best, winner = candidate, label

    with tempfile.TemporaryDirectory(prefix='texture-') as temporary:
        source = Path(temporary) / 'source.png'
        output = Path(temporary) / 'output.png'
        source.write_bytes(original)

        def run_oxipng(command):
            result = subprocess.run(command, capture_output=True, text=True,
                                    env={**os.environ, 'RAYON_NUM_THREADS': '1'}, timeout=600)
            if result.returncode:
                raise RuntimeError(f'OxiPNG failed for {name}: {result.stderr}')
            return output.read_bytes()

        for use_zopfli in (False, True):
            command = [oxipng, '-o', 'max', '--out', str(output)]
            if use_zopfli:
                # Upstream recommends fast filter evaluation before Zopfli.
                # Small textures also get exhaustive ZopfliPNG filter trials.
                command += ['--zopfli', '--zi', '30', '--fast']
            if keep:
                command += ['--keep', ','.join(keep)]
            # APNG transformations are disabled by oxipng; never flatten animation.
            command += [str(source)]
            candidate = run_oxipng(command)
            # OxiPNG can discard sRGB on conversion to grayscale even with
            # --keep sRGB. Retry without grayscale conversion to retain it.
            if 'sRGB' in keep and not any(k == b'sRGB' for k, _ in chunks(candidate)):
                output.unlink()
                candidate = run_oxipng([oxipng, '--ng', *command[1:]])
            consider(candidate, 'oxipng-zopfli' if use_zopfli else 'oxipng-libdeflate')
            output.unlink()

        # ZopfliPNG has different color/filter heuristics. Try both the original
        # and OxiPNG's best representation; ZopfliPNG does not support animation.
        if not animated:
            import zopfli.png
            seeds = list(dict.fromkeys((original, best)))
            width, height = struct.unpack('>II', parsed[0][1][:8])
            for seed in seeds:
                consider(zopfli.png.optimize(
                    seed, lossy_transparent=False, lossy_8bit=False,
                    # Full filter trials on tiny sprites; automatic preselection
                    # avoids multi-minute searches per large GUI/background.
                    filter_strategies='01234mepb' if width * height <= 4096 else None,
                    keepchunks=keep,
                    num_iterations=30, num_iterations_large=30,
                ), 'zopflipng')

    if best != original:
        path.write_bytes(best)
    return name, {
        'input_sha256': sha256(original),
        'sha256': sha256(best),
        'before_bytes': len(original),
        'after_bytes': len(best),
        'optimizer': winner,
    }


def optimize_repository(root, workers=2, oxipng='oxipng', report=None):
    files, records, pending = inventory(root)
    # Remove deleted paths while preserving records for unchanged textures.
    records = {name: records[name] for name in files if name not in pending}
    results = []
    if pending:
        version = subprocess.check_output([oxipng, '--version'], text=True).strip()
        if version != 'oxipng 10.2.1':
            raise ValueError(f'Expected oxipng 10.2.1, got {version}')
        tasks = [(str(root), name, oxipng) for name in pending]
        with ProcessPoolExecutor(max_workers=workers) as pool:
            futures = [pool.submit(optimize_file, task) for task in tasks]
            for future in as_completed(futures):
                name, record = future.result()
                print(f"{name}: {record['before_bytes']} -> {record['after_bytes']} "
                      f"({record['optimizer']})", flush=True)
                records[name] = record
                results.append((name, record))

    manifest_path = root / MANIFEST
    if files or manifest_path.exists():
        manifest_path.parent.mkdir(parents=True, exist_ok=True)
        manifest_path.write_text(json.dumps({
            'version': 1, 'recipe': recipe(), 'files': dict(sorted(records.items())),
        }, indent=2, ensure_ascii=False) + '\n', encoding='utf-8')

    before = sum(record['before_bytes'] for _, record in results)
    after = sum(record['after_bytes'] for _, record in results)
    changed = sum(record['after_bytes'] < record['before_bytes'] for _, record in results)
    text = ('## Lossless texture optimization\n\n'
            f'Checked {len(files)} tracked PNG/APNG files; processed {len(pending)} '
            f'new/changed files; reduced {changed} files.\n\n'
            f'Processed bytes: {before:,} → {after:,}; saved {before - after:,} bytes.\n\n'
            'Compared OxiPNG 10.2.1 (libdeflate and Zopfli) and ZopfliPNG '
            '(zopfli 0.4.0). Only smaller candidates are used. '
            'Exact RGBA pixels (including transparent RGB and 16-bit samples), '
            'animation frames/controls and metadata were verified.\n\n'
            'This PR also records processed hashes in `.github/texture-optimization.json`, '
            'including files already at their smallest tested size. Merge the records '
            'to avoid repeating unchanged work.\n')
    if report:
        Path(report).write_text(text, encoding='utf-8')
    if os.environ.get('GITHUB_STEP_SUMMARY'):
        with open(os.environ['GITHUB_STEP_SUMMARY'], 'a', encoding='utf-8') as summary:
            summary.write(text)
    print(f'Processed {len(pending)}; reduced {changed}; saved {before - after} bytes.')
    return results


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--root', type=Path, default=Path.cwd())
    parser.add_argument('--scan', action='store_true', help='Scan without installing image tools')
    parser.add_argument('--workers', type=int, default=2)
    parser.add_argument('--oxipng', default='oxipng')
    parser.add_argument('--report', type=Path)
    args = parser.parse_args()
    if args.workers < 1:
        parser.error('--workers must be positive')
    if args.scan:
        files, _, pending = inventory(args.root)
        print(f'{len(files)} tracked PNG/APNG files; {len(pending)} require optimization.')
        if os.environ.get('GITHUB_OUTPUT'):
            with open(os.environ['GITHUB_OUTPUT'], 'a', encoding='utf-8') as output:
                output.write(f'pending={str(bool(pending)).lower()}\n')
    else:
        optimize_repository(args.root, args.workers, args.oxipng, args.report)


if __name__ == '__main__':
    main()
