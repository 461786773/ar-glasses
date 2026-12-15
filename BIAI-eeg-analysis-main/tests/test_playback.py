"""Recording CSV and playback clock tests without serial hardware or a display."""

from __future__ import annotations

import csv
import sys
import unittest
from pathlib import Path
from tempfile import TemporaryDirectory

import numpy as np

ROOT = Path(__file__).resolve().parents[1]
if str(ROOT) not in sys.path:
    sys.path.insert(0, str(ROOT))

from biai_eeg.parser import FS, RAW_SAMPLES
from biai_eeg.playback import PLAYBACK_SPEEDS, Playback, load_playback
from biai_eeg.recording import Recording
from biai_eeg.stream import RawFrame
from biai_eeg.wave import build_wave

_HEADER = ("相对秒", "原始码值", "最近质量")


class PlaybackTests(unittest.TestCase):
    def setUp(self):
        temp = TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.folder = Path(temp.name)

    def _write_csv(self, rows, *, header=_HEADER, encoding="utf-8") -> Path:
        path = self.folder / "samples.csv"
        with path.open("w", encoding=encoding, newline="") as handle:
            writer = csv.writer(handle)
            writer.writerow(header)
            writer.writerows(rows)
        return path

    def test_load_recording_by_folder_and_csv(self):
        directory = self.folder / "data"
        recording = Recording(directory, demo=True)
        values = np.arange(-128, 128)
        for seq, quality in enumerate((None, 0, 25, 200)):
            recording.append(RawFrame(tick_ms=500 * seq, samples=values + seq, seq=seq), quality)
        self.assertTrue(recording.finish())
        self.assertEqual(recording.directory.parent, directory)

        for source in (recording.directory, recording.csv_path):
            with self.subTest(source=source):
                data = load_playback(source)
                self.assertEqual(data.path, recording.csv_path)
                self.assertEqual(data.duration, 2.0)
                np.testing.assert_array_equal(data.samples, np.concatenate([values + i for i in range(4)]))
                np.testing.assert_array_equal(data.seconds, np.arange(4 * RAW_SAMPLES) / FS)
                playback = Playback(data)
                for seq, quality in enumerate((None, 0, 25, 200)):
                    playback.seek(0.5 * seq)
                    snap = playback.snapshot()
                    self.assertEqual(snap.quality, quality)
                    self.assertEqual(snap.samples[-1], values[0] + seq)

    def test_rejects_unreadable_or_invalid_csv(self):
        with self.assertRaisesRegex(ValueError, "找不到录制 CSV"):
            load_playback(self.folder)
        with self.assertRaisesRegex(ValueError, "请选择录制文件夹或 CSV"):
            load_playback(self.folder / "waveform.png")
        with self.assertRaisesRegex(ValueError, "CSV 缺少列：最近质量"):
            load_playback(self._write_csv([(0, -4)], header=_HEADER[:-1]))
        with self.assertRaisesRegex(ValueError, "没有波形样本"):
            load_playback(self._write_csv([]))

        cases = (
            ([(0, 12)], "第 2 行的样本格式有误"),
            ([(0, "坏值", 25)], "第 2 行的样本格式有误"),
            ([(0, 12, "坏值")], "第 2 行的样本格式有误"),
            ([(0, -32769, 25)], "第 2 行的原始码值或最近质量超出范围"),
            ([(0, 12, 256)], "第 2 行的原始码值或最近质量超出范围"),
            ([("nan", 12, 0)], "第 2 行的相对秒"),
            ([(-1, 12, 0)], "第 2 行的相对秒"),
            ([(1, 12, ""), (1, 18, 25)], "第 3 行的相对秒"),
            ([(1, 12, ""), (0, 18, 25)], "第 3 行的相对秒"),
        )
        for rows, message in cases:
            with self.subTest(rows=rows), self.assertRaisesRegex(ValueError, message):
                load_playback(self._write_csv(rows))

        path = self.folder / "samples.csv"
        path.write_bytes(b"\xff\xfe\x00")
        with self.assertRaisesRegex(ValueError, "UTF-8 CSV"):
            load_playback(path)
        path.write_text("相对秒,原始码值,最近质量\n0,12,\"25\n", encoding="utf-8")
        with self.assertRaisesRegex(ValueError, "无法读取"):
            load_playback(path)

    def test_clock_pause_seek_restart_and_speed_change(self):
        path = self._write_csv([(0, 1, ""), (0.5, 2, 0), (1.0, 3, 25), (2.0, 4, 200)])
        clock = _Clock()
        playback = Playback(load_playback(path), clock=clock)
        playback.play()
        clock.advance(0.75)
        playback.set_speed(2.0)
        self.assertEqual(playback.snapshot().position, 0.75)
        self.assertEqual(playback.snapshot().quality, 0)
        clock.advance(0.25)
        playback.pause()
        clock.advance(10.0)
        self.assertEqual(playback.snapshot().position, 1.25)
        self.assertFalse(playback.playing)
        self.assertEqual(playback.snapshot().quality, 25)

        for speed in PLAYBACK_SPEEDS:
            with self.subTest(speed=speed):
                playback.seek(-1.0)
                playback.set_speed(speed)
                self.assertEqual(playback.snapshot().position, 0.0)
                playback.play()
                clock.advance(0.25)
                self.assertEqual(playback.snapshot().position, 0.25 * speed)
                playback.pause()
        with self.assertRaisesRegex(ValueError, "不支持"):
            playback.set_speed(3.0)

        playback.seek(0.0)
        playback.play()
        clock.advance(2.0)
        completed = playback.snapshot()
        self.assertFalse(completed.playing)
        self.assertEqual(completed.position, playback.duration)
        self.assertEqual(completed.quality, 200)
        playback.play()
        self.assertEqual(playback.snapshot().position, 0.0)
        self.assertIsNone(playback.snapshot().quality)
        playback.seek(1.0)
        clock.advance(0.125)
        self.assertEqual(playback.snapshot().position, 2.0)
        playback.seek(99.0)
        self.assertEqual(playback.snapshot().position, playback.duration)
        self.assertFalse(playback.playing)

    def test_last_four_seconds_keep_time_and_quality_aligned(self):
        path = self._write_csv(
            (i / FS, -32768 if i == 5 * FS else i, 0 if i < 5 * FS else 200)
            for i in range(6 * FS)
        )
        playback = Playback(load_playback(path))
        playback.seek(5.0)
        snap = playback.snapshot()
        np.testing.assert_array_equal(snap.samples[:-1], np.arange(FS + 1, 5 * FS))
        self.assertEqual(snap.samples[-1], -32768)
        self.assertEqual(snap.quality, 200)
        self.assertEqual(snap.samples.size, 4 * FS)
        self.assertEqual(snap.sample_ages[-1], 0.0)
        self.assertEqual(snap.n_clip, 5 * FS - 2047 + 1)
        playback.seek(playback.duration)
        self.assertEqual(playback.snapshot().samples.size, 4 * FS)
        playback.seek(4.0)
        self.assertEqual(playback.snapshot().samples[-1], 4 * FS)
        self.assertEqual(playback.snapshot().quality, 0)

    def test_wave_geometry_uses_relative_seconds_and_shared_rail(self):
        path = self._write_csv([(0, 0, ""), (0.5, 2047, 25), (2, 500, 200)], encoding="utf-8-sig")
        playback = Playback(load_playback(path))
        playback.seek(0.75)
        snap = playback.snapshot()
        self.assertEqual(snap.quality, 25)
        geom = build_wave(snap.samples, playback.capacity, 800, 360, sample_ages=snap.sample_ages)
        right = geom.plot_left + geom.plot_width
        np.testing.assert_allclose(geom.xs, [right - geom.plot_width * age / 4 for age in (0.75, 0.25)])
        self.assertEqual(geom.ys[-1], geom.rail_pos_y)
        self.assertEqual(snap.n_clip, 1)


class _Clock:
    def __init__(self):
        self.now = 10.0

    def __call__(self):
        return self.now

    def advance(self, seconds):
        self.now += seconds


if __name__ == "__main__":
    unittest.main()
