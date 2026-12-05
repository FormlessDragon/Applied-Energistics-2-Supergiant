from io import BytesIO
import json
from pathlib import Path
import shutil
import struct
import subprocess
import tempfile
import unittest
from unittest.mock import patch

import png

import optimize


def image(rows=None, bitdepth=8):
    rows = rows or [[30, 90, 210, 0, 50, 70, 100, 255] * 8] * 16
    stream = BytesIO()
    png.Writer(len(rows[0]) // 4, len(rows), greyscale=False, alpha=True,
               bitdepth=bitdepth, compression=0).write(stream, rows)
    return stream.getvalue()


def add_metadata(data, kind=b'gAMA', payload=struct.pack('>I', 45455)):
    return data[:33] + optimize.pack_chunk(kind, payload) + data[33:]


def animation(second=None, fallback=False):
    first = image()
    second = second or image([[10, 20, 30, 255] * 16] * 16)
    parsed = optimize.chunks(first)
    header = parsed[0][1]
    first_data = b''.join(payload for kind, payload in parsed if kind == b'IDAT')
    second_data = b''.join(payload for kind, payload in optimize.chunks(second) if kind == b'IDAT')
    width, height = struct.unpack('>II', header[:8])

    def control(sequence):
        return optimize.pack_chunk(b'fcTL', struct.pack('>IIIIIHHBB',
                                   sequence, width, height, 0, 0, 1, 10, 0, 0))

    data = optimize.SIGNATURE + optimize.pack_chunk(b'IHDR', header)
    data += optimize.pack_chunk(b'acTL', struct.pack('>II', 1 if fallback else 2, 0))
    if not fallback:
        data += control(0)
    data += optimize.pack_chunk(b'IDAT', first_data)
    data += control(0 if fallback else 1)
    data += optimize.pack_chunk(b'fdAT', struct.pack('>I', 1 if fallback else 2) + second_data)
    return data + optimize.pack_chunk(b'IEND', b'')


class ValidationTests(unittest.TestCase):
    def test_transparent_rgb_is_not_discarded(self):
        a = image([[1, 2, 3, 0]])
        b = image([[9, 2, 3, 0]])
        self.assertNotEqual(optimize.snapshot(a), optimize.snapshot(b))

    def test_16_bit_precision_is_preserved(self):
        a = image([[1000, 2000, 3000, 65535]], bitdepth=16)
        b = image([[1001, 2000, 3000, 65535]], bitdepth=16)
        self.assertNotEqual(optimize.snapshot(a), optimize.snapshot(b))

    def test_lossless_depth_change_compares_equal(self):
        a = image([[17, 34, 51, 255]])
        b = image([[4369, 8738, 13107, 65535]], bitdepth=16)
        self.assertEqual(optimize.snapshot(a), optimize.snapshot(b))

    def test_metadata_is_checked(self):
        self.assertNotEqual(optimize.snapshot(image()), optimize.snapshot(add_metadata(image())))

    def test_every_apng_frame_is_checked_including_fallback(self):
        different = image([[100, 20, 30, 255] * 16] * 16)
        for fallback in (False, True):
            with self.subTest(fallback=fallback):
                self.assertNotEqual(optimize.snapshot(animation(fallback=fallback)),
                                    optimize.snapshot(animation(different, fallback=fallback)))


@unittest.skipUnless(shutil.which('oxipng'), 'Requires pinned oxipng on PATH')
class OptimizerTests(unittest.TestCase):
    def setUp(self):
        self.directory = tempfile.TemporaryDirectory(prefix='texture-test-')
        self.addCleanup(self.directory.cleanup)
        self.root = Path(self.directory.name)
        subprocess.run(['git', 'init', '--quiet', str(self.root)], check=True)

    def track(self, name, data):
        path = self.root / name
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_bytes(data)
        subprocess.run(['git', '-C', str(self.root), 'add', '--', name], check=True)
        return path

    def test_bootstrap_incremental_changes_deletions_and_recipe(self):
        source = image()
        path = self.track('textures/a space.PNG', source)
        self.track('ignored.jpg', b'not a PNG')
        self.assertEqual(optimize.inventory(self.root)[2], ['textures/a space.PNG'])
        report = self.root / 'report.md'
        first = optimize.optimize_repository(self.root, report=report)
        self.assertEqual(len(first), 1)
        self.assertLess(path.stat().st_size, len(source))
        self.assertEqual(optimize.snapshot(source), optimize.snapshot(path.read_bytes()))
        manifest_path = self.root / optimize.MANIFEST
        recorded = manifest_path.read_bytes()
        # An unchanged run must not need the compressor or rewrite the manifest.
        self.assertEqual(optimize.optimize_repository(self.root, oxipng='missing-tool'), [])
        self.assertEqual(manifest_path.read_bytes(), recorded)
        self.assertIn('saved', report.read_text(encoding='utf-8'))
        path.write_bytes(image([[5, 10, 15, 0] * 16] * 16))
        self.assertEqual(optimize.inventory(self.root)[2], ['textures/a space.PNG'])
        optimize.optimize_repository(self.root)
        # Even a file that cannot shrink needs a record, otherwise it retries forever.
        self.assertEqual(optimize.inventory(self.root)[2], [])
        self.track('textures/new.png', source)
        self.assertEqual(optimize.inventory(self.root)[2], ['textures/new.png'])
        subprocess.run(['git', '-C', str(self.root), 'rm', '--quiet', '-f', '--',
                        'textures/a space.PNG'], check=True)
        optimize.optimize_repository(self.root)
        manifest = json.loads(manifest_path.read_text(encoding='utf-8'))
        self.assertEqual(list(manifest['files']), ['textures/new.png'])
        manifest['recipe'] = 'old-optimizer'
        manifest_path.write_text(json.dumps(manifest), encoding='utf-8')
        self.assertEqual(optimize.inventory(self.root)[2], ['textures/new.png'])

    def test_metadata_16_bit_and_animation_survive_real_optimizers(self):
        samples = [add_metadata(image()),
                   image([[1001, 2003, 3005, 0, 4011, 5013, 6017, 65535]] * 16, bitdepth=16),
                   animation(), animation(fallback=True)]
        for index, source in enumerate(samples):
            with self.subTest(index=index):
                name = f'{index}.png'
                path = self.track(name, source)
                _, record = optimize.optimize_file((str(self.root), name, 'oxipng'))
                self.assertEqual(optimize.snapshot(source), optimize.snapshot(path.read_bytes()))
                self.assertLessEqual(record['after_bytes'], record['before_bytes'])

    def test_srgb_is_retained_for_monochrome_palette_texture(self):
        stream = BytesIO()
        png.Writer(16, 16, palette=[(255, 255, 255)], bitdepth=8).write(stream, [[0] * 16] * 16)
        source = add_metadata(stream.getvalue(), b'sRGB', b'\x00')
        path = self.track('white.png', source)
        optimize.optimize_file((str(self.root), 'white.png', 'oxipng'))
        self.assertEqual(optimize.snapshot(source), optimize.snapshot(path.read_bytes()))

    def test_bad_candidate_fails_without_replacing_source_or_recording(self):
        source = image()
        path = self.track('texture.png', source)

        def corrupt_output(command, **kwargs):
            Path(command[command.index('--out') + 1]).write_bytes(image([[0, 0, 0, 255]]))
            return subprocess.CompletedProcess(command, 0)

        with patch.object(optimize.subprocess, 'run', side_effect=corrupt_output):
            with self.assertRaisesRegex(ValueError, 'changed pixels'):
                optimize.optimize_file((str(self.root), 'texture.png', 'oxipng'))
        self.assertEqual(path.read_bytes(), source)
        self.assertFalse((self.root / optimize.MANIFEST).exists())

    def test_already_small_image_gets_a_record_without_growing(self):
        self.track('tiny.png', image([[0, 0, 0, 255]]))
        optimize.optimize_repository(self.root)
        small = (self.root / 'tiny.png').read_bytes()
        (self.root / optimize.MANIFEST).unlink()
        optimize.optimize_repository(self.root)
        self.assertEqual((self.root / 'tiny.png').read_bytes(), small)
        self.assertEqual(optimize.inventory(self.root)[2], [])


if __name__ == '__main__':
    unittest.main()
