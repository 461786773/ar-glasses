"""Synthetic serial and UDP tests for the live window, with no device captures."""

from __future__ import annotations

import csv
import gc
import json
import os
import shutil
import socket
import subprocess
import sys
import threading
import time
import unittest
from pathlib import Path
from tempfile import TemporaryDirectory
from unittest.mock import patch

import numpy as np

ROOT = Path(__file__).resolve().parents[1]
if str(ROOT) not in sys.path:
    sys.path.insert(0, str(ROOT))

from biai_eeg.demo_stream import DEMO_QUALITIES, demo_bytes, demo_quality
from biai_eeg.live import CONNECTED, DEMO, DISCONNECTED, ERROR, SERIAL, WIFI, LiveSession
from biai_eeg.parser import FS
from biai_eeg.quality_style import GRAY, GREEN, IDLE, LEGEND, ORANGE, quality_appearance
from biai_eeg.recording import _waveform_points
from biai_eeg.serial_link import (
    BAUD_RATE,
    PortInfo,
    SerialLink,
    explain_open_error,
    list_serial_ports,
    serial_settings,
    sort_ports,
)
from biai_eeg.stream import QualityFrame, StreamDecoder, encode_frame
from biai_eeg.scale import counts_to_estimated_uv, estimated_uv_per_count
from biai_eeg.wave import (
    COUNT_RAIL,
    RAIL_NEG,
    RAIL_POS,
    Y_LIMIT,
    build_wave,
    decimate_minmax,
    rail_tick_label,
)
from biai_eeg.wifi_link import UdpStats

KNOWN_SHORT_Q200 = bytes.fromhex("a55a000a1001000003e8010001c81371")


def quality_payload(tick: int, quality: int, extra_tlvs: bytes = b"") -> bytes:
    if extra_tlvs:
        return int(tick).to_bytes(4, "big") + extra_tlvs
    return int(tick).to_bytes(4, "big") + bytes((1, 0, 1, quality & 0xFF))


def raw_payload(tick: int, samples) -> bytes:
    sample_bytes = np.asarray(samples, dtype=">i2").tobytes()
    return int(tick).to_bytes(4, "big") + (256).to_bytes(2, "big") + sample_bytes


def quality_frame(tick: int, quality: int, seq: int = 1, extra_tlvs: bytes = b"") -> bytes:
    return encode_frame(0x10, seq, quality_payload(tick, quality, extra_tlvs))


def raw_frame(tick: int, samples, seq: int = 1) -> bytes:
    return encode_frame(0x11, seq, raw_payload(tick, samples))


class StreamTests(unittest.TestCase):
    def test_encode_matches_frozen_short_quality_frame(self):
        frame = encode_frame(0x10, 0x01, bytes.fromhex("000003e8010001c8"))
        self.assertEqual(frame, KNOWN_SHORT_Q200)
        self.assertEqual(len(frame), 16)
        self.assertEqual(frame[2:4], bytes.fromhex("00 0a"))

    def test_known_short_frame_quality_200(self):
        found = StreamDecoder().feed(KNOWN_SHORT_Q200)
        self.assertEqual(len(found), 1)
        self.assertEqual(found[0].quality, 200)
        self.assertEqual(found[0].tick_ms, 1000)

    def test_long_frame_keeps_type0_only(self):
        tail = bytes.fromhex("04 00 01 19 01 01 F1 02 01 03 03 01 DB")
        frame = quality_frame(2000, 25, extra_tlvs=tail)
        self.assertEqual(len(frame), 25)
        self.assertEqual(frame[2:4], bytes.fromhex("00 13"))
        found = StreamDecoder().feed(frame)
        self.assertEqual(found[0].quality, 25)
        self.assertNotEqual(found[0].quality, 241)
        self.assertNotEqual(found[0].quality, 219)

    def test_emotion_alone_is_not_quality(self):
        payload = (0).to_bytes(4, "big") + bytes.fromhex("01 01 01 F1")
        found = StreamDecoder().feed(encode_frame(0x10, 1, payload))
        self.assertEqual(found, [])

    def test_other_command_is_ignored(self):
        payload = (0).to_bytes(4, "big") + bytes.fromhex("01 00 01 00")
        decoder = StreamDecoder()
        found = decoder.feed(encode_frame(0x12, 1, payload))
        self.assertEqual(found, [])
        self.assertEqual(decoder.n_crc_fail, 0)
        self.assertEqual(decoder.n_ignored, 1)

    def test_byte_at_a_time_and_header_split(self):
        frame = quality_frame(50, 26)
        decoder = StreamDecoder()
        found = []
        for index in range(len(frame)):
            found.extend(decoder.feed(frame[index : index + 1]))
        self.assertEqual([item.quality for item in found], [26])
        self.assertEqual(decoder.n_crc_fail, 0)
        self.assertEqual(decoder.pending, b"")

    def test_headerless_continuation_is_not_a_crc_failure(self):
        frame = quality_frame(1000, 51)
        decoder = StreamDecoder()
        self.assertEqual(decoder.feed(frame[:7]), [])
        self.assertEqual(decoder.n_crc_fail, 0)
        self.assertTrue(decoder.pending)
        self.assertEqual(decoder.feed(frame[7:12]), [])
        self.assertEqual(decoder.n_crc_fail, 0)
        found = decoder.feed(frame[12:])
        self.assertEqual([item.quality for item in found], [51])
        self.assertEqual(decoder.n_crc_fail, 0)

    def test_two_frames_in_one_chunk_keep_order(self):
        blob = quality_frame(10, 54, seq=1) + quality_frame(20, 55, seq=2)
        found = StreamDecoder().feed(blob)
        self.assertEqual([item.quality for item in found], [54, 55])
        self.assertEqual([item.tick_ms for item in found], [10, 20])

    def test_partial_tail_after_a_full_frame(self):
        done = quality_frame(1, 80)
        later = quality_frame(2, 0, seq=2)
        decoder = StreamDecoder()
        found = decoder.feed(done + later[:5])
        self.assertEqual([item.quality for item in found], [80])
        self.assertEqual(decoder.n_crc_fail, 0)
        self.assertEqual(decoder.pending, later[:5])
        found = decoder.feed(later[5:])
        self.assertEqual([item.quality for item in found], [0])

    def test_bad_crc_counts_and_neighbor_is_kept(self):
        good_1 = quality_frame(0, 1)
        bad = bytearray(quality_frame(20, 3))
        bad[8] ^= 0xFF
        good_2 = quality_frame(10, 2, seq=2)
        decoder = StreamDecoder()
        found = decoder.feed(good_1 + bytes(bad) + good_2)
        self.assertEqual([item.quality for item in found], [1, 2])
        self.assertEqual(decoder.n_crc_fail, 1)

    def test_leading_garbage_then_a_frame(self):
        frame = quality_frame(0, 25)
        decoder = StreamDecoder()
        found = decoder.feed(b"\x00\x11\x22" + frame)
        self.assertEqual([item.quality for item in found], [25])
        self.assertGreaterEqual(decoder.n_skipped, 3)
        self.assertEqual(decoder.n_crc_fail, 0)

    def test_split_a5_is_still_a_header(self):
        frame = quality_frame(0, 80)
        decoder = StreamDecoder()
        self.assertEqual(decoder.feed(b"\x11\xa5"), [])
        found = decoder.feed(frame[1:])
        self.assertEqual([item.quality for item in found], [80])

    def test_absurd_length_does_not_swallow_the_next_frame(self):
        frame = quality_frame(0, 25)
        decoder = StreamDecoder()
        found = decoder.feed(bytes.fromhex("a55affff") + frame)
        self.assertEqual([item.quality for item in found], [25])
        self.assertEqual(decoder.n_crc_fail, 0)

    def test_embedded_header_bytes_stay_inside_the_sample(self):
        samples = np.zeros(256, dtype=np.int16)
        samples[10] = np.int16(int.from_bytes(b"\xa5\x5a", "big", signed=True))
        frame = raw_frame(0, samples)
        self.assertEqual(frame[32:34], b"\xa5\x5a")
        whole = StreamDecoder().feed(frame)
        split = StreamDecoder()
        parts = []
        parts.extend(split.feed(frame[:32]))
        self.assertEqual(parts, [])
        self.assertEqual(split.n_crc_fail, 0)
        parts.extend(split.feed(frame[32:]))
        self.assertEqual(len(whole), 1)
        self.assertEqual(len(parts), 1)
        self.assertEqual(int(whole[0].samples[10]), -23206)
        self.assertEqual(int(parts[0].samples[10]), -23206)
        self.assertEqual(int(whole[0].samples[0]), 0)

    def test_samples_stay_in_raw_codes(self):
        samples = np.full(256, 1000, dtype=np.int16)
        found = StreamDecoder().feed(raw_frame(0, samples))
        self.assertEqual(int(found[0].samples[0]), 1000)
        self.assertNotAlmostEqual(float(found[0].samples[0]), 1000 * 0.2197, places=3)

    def test_short_raw_is_not_a_waveform(self):
        payload = (0).to_bytes(4, "big") + (256).to_bytes(2, "big") + b"\x00\x01" * 10
        decoder = StreamDecoder()
        self.assertEqual(decoder.feed(encode_frame(0x11, 1, payload)), [])
        self.assertEqual(decoder.n_crc_fail, 0)


class QualityColorTests(unittest.TestCase):
    def test_only_zero_is_green(self):
        self.assertEqual(quality_appearance(0).color, GREEN)
        self.assertEqual(quality_appearance(0).label, "无噪声")
        for value in (1, 25, 26, 51, 54, 55, 80, 199, 255):
            look = quality_appearance(value)
            self.assertEqual(look.color, ORANGE, value)
            self.assertNotEqual(look.color, GREEN)
            self.assertEqual(look.label, "有噪声")
        off = quality_appearance(200)
        self.assertEqual(off.color, GRAY)
        self.assertEqual(off.label, "未贴合")
        self.assertNotEqual(off.color, GREEN)
        waiting = quality_appearance(None)
        self.assertNotEqual(waiting.color, GREEN)
        self.assertNotIn("已戴好", LEGEND)
        self.assertNotIn("良好", LEGEND)

    def test_flat_midrange_is_not_described_as_a_good_fit(self):
        session = LiveSession()
        session.feed(quality_frame(0, 25))
        session.feed(raw_frame(100, np.zeros(256, dtype=np.int16)))
        snap = session.snapshot()
        self.assertEqual(snap.quality, 25)
        self.assertEqual(snap.appearance.color, ORANGE)
        self.assertEqual(snap.appearance.label, "有噪声")
        self.assertTrue(snap.latest_flat)
        self.assertNotIn("已戴好", snap.appearance.label)


class SessionTests(unittest.TestCase):
    def test_quality_and_waveform_update(self):
        session = LiveSession()
        samples = np.arange(256, dtype=np.int16)
        session.feed(quality_frame(0, 0) + raw_frame(100, samples))
        snap = session.snapshot()
        self.assertEqual(snap.quality, 0)
        self.assertEqual(snap.appearance.color, GREEN)
        self.assertEqual(snap.n_quality, 1)
        self.assertEqual(snap.n_raw, 1)
        self.assertEqual(int(snap.samples[0]), 0)
        self.assertEqual(int(snap.samples[50]), 50)
        self.assertEqual(int(snap.samples[-1]), 255)
        self.assertEqual(snap.samples.size, 256)
        self.assertFalse(snap.latest_flat)
        self.assertNotAlmostEqual(float(snap.samples[50]), 50 * 0.2197, places=3)

    def test_latest_quality_replaces_the_previous_one(self):
        session = LiveSession()
        session.feed(quality_frame(0, 25))
        session.feed(quality_frame(1000, 200, seq=2))
        snap = session.snapshot()
        self.assertEqual(snap.quality, 200)
        self.assertEqual(snap.appearance.color, GRAY)
        self.assertEqual(snap.n_quality, 2)

    def test_clip_and_flat(self):
        session = LiveSession()
        session.feed(raw_frame(0, np.zeros(256, dtype=np.int16)))
        self.assertTrue(session.snapshot().latest_flat)
        clipped = np.zeros(256, dtype=np.int16)
        clipped[0] = 2047
        clipped[1] = -2048
        clipped[2] = 2046
        session.feed(raw_frame(500, clipped, seq=2))
        snap = session.snapshot()
        self.assertEqual(snap.n_clip, 2)
        self.assertFalse(snap.latest_flat)

    def test_window_scrolls_off_the_oldest_packet(self):
        session = LiveSession()
        for index in range(9):
            session.feed(raw_frame(index * 500, np.full(256, index, dtype=np.int16), seq=index))
        snap = session.snapshot()
        self.assertEqual(snap.capacity, 2048)
        self.assertEqual(snap.samples.size, 2048)
        self.assertNotIn(0, set(int(value) for value in snap.samples[:256]))
        self.assertEqual(int(snap.samples[0]), 1)
        self.assertEqual(int(snap.samples[-1]), 8)

    def test_connection_state(self):
        session = LiveSession()
        session.begin("COM3")
        snap = session.snapshot()
        self.assertFalse(snap.connected)
        self.assertEqual(snap.port, "COM3")
        session.mark_connected()
        self.assertTrue(session.snapshot().connected)
        self.assertEqual(session.snapshot().state, CONNECTED)
        session.feed(raw_frame(0, np.full(256, 3, dtype=np.int16)))
        session.mark_disconnected()
        snap = session.snapshot()
        self.assertEqual(snap.state, DISCONNECTED)
        self.assertFalse(snap.connected)
        self.assertEqual(int(snap.samples[0]), 3)
        session.fail("找不到串口 COM3。")
        session.mark_connected()
        snap = session.snapshot()
        self.assertEqual(snap.state, ERROR)
        self.assertFalse(snap.connected)
        self.assertIn("找不到", snap.error or "")

    def test_begin_clears_a_partial_frame(self):
        session = LiveSession()
        frame = quality_frame(0, 25)
        session.feed(frame[:8])
        session.begin("COM4")
        session.feed(frame[8:])
        self.assertIsNone(session.snapshot().quality)
        session.feed(frame)
        self.assertEqual(session.snapshot().quality, 25)

    def test_session_tracks_source_and_ignores_input_from_inactive_links(self):
        session = LiveSession()
        session.begin(source=WIFI, listen_endpoint=("0.0.0.0", 9000))
        session.mark_connected()
        with self.assertRaises(RuntimeError):
            session.begin("COM3")
        with self.assertRaises(RuntimeError):
            session.mark_demo()
        stats = UdpStats(sender=("127.0.0.1", 12345), result_packets=1, result_lost=2)
        session.feed_frames([QualityFrame(12, 25, 3)], stats, 60)
        session.feed(quality_frame(0, 0))
        self.assertEqual(session.snapshot().quality, 25)
        self.assertEqual(session.snapshot().bytes_in, 60)
        self.assertEqual(session.snapshot().udp_stats, stats)

        session.mark_disconnected()
        session.feed_frames([QualityFrame(25, 0, 4)], stats, 60)
        self.assertEqual(session.snapshot().quality, 25)
        session.begin("COM3")
        session.feed_frames([QualityFrame(25, 0, 4)], stats, 60)
        snap = session.snapshot()
        self.assertEqual(snap.source, SERIAL)
        self.assertIsNone(snap.quality)
        self.assertIsNone(snap.listen_endpoint)
        self.assertIsNone(snap.udp_stats)

    def test_demo_script_cycles_the_documented_qualities(self):
        session = LiveSession()
        seen: list[int] = []
        for step in range(16):
            session.feed(demo_bytes(step))
            if step % 2 == 0:
                seen.append(demo_quality(step))
        self.assertEqual(tuple(seen), DEMO_QUALITIES)
        snap = session.snapshot()
        self.assertEqual(snap.n_raw, 16)
        self.assertEqual(snap.quality, 0)
        self.assertEqual(snap.appearance.color, GREEN)
        self.assertGreater(float(np.max(np.abs(snap.samples))), 200)
        self.assertLess(float(np.max(np.abs(snap.samples))), 2047)
        self.assertFalse(snap.latest_flat)


class RecordingTests(unittest.TestCase):
    def test_recording_outlasts_the_live_window_and_preserves_sample_order(self):
        session = LiveSession()
        session.begin("COM3")
        session.mark_connected()
        session.feed(raw_frame(0, np.full(256, -999, dtype=np.int16)))
        packets = [np.full(256, step, dtype=np.int16) for step in range(10)]
        packets[0][10:12] = [-2048, 2047]
        with TemporaryDirectory() as temp:
            directory = session.start_recording(temp)
            session.feed(quality_frame(499, 0))
            bad = raw_frame(499, np.full(256, 999, dtype=np.int16))
            session.feed(bad[:-1] + bytes([bad[-1] ^ 1]))
            for step, values in enumerate(packets):
                frame = raw_frame((step + 1) * 500, values, seq=8 + step)
                session.feed(frame[:30])
                session.feed(frame[30:])

            snap = session.snapshot()
            self.assertEqual(snap.n_crc_fail, 1)
            self.assertEqual(snap.samples.size, FS * 4)
            self.assertEqual(snap.recording_samples, 2560)
            self.assertTrue((directory / "samples.csv").is_file())
            recording = session.stop_recording()
            session.feed(raw_frame(5500, np.full(256, 999, dtype=np.int16)))
            self.assertTrue(recording.finish())
            self.assertEqual(recording.waveform_path.read_bytes()[:8], b"\x89PNG\r\n\x1a\n")

            with recording.csv_path.open(encoding="utf-8-sig", newline="") as handle:
                rows = list(csv.DictReader(handle))
            self.assertEqual(len(rows), 2560)
            np.testing.assert_array_equal([int(row["原始码值"]) for row in rows], np.concatenate(packets))
            self.assertEqual(rows[0]["相对秒"], "0.000000000")
            self.assertAlmostEqual(float(rows[-1]["相对秒"]), 2559 / FS, places=8)
            self.assertEqual(rows[0]["最近质量"], "0")
            self.assertEqual(rows[256]["设备时间戳(ms)"], "1000")
            self.assertEqual(rows[256]["帧序号"], "9")
            self.assertEqual(rows[256]["点序号"], "0")
            self.assertAlmostEqual(float(rows[10]["估算微伏"]), counts_to_estimated_uv(-2048), places=6)
            seconds, counts = _waveform_points(recording.csv_path, recording.n_samples)
            for index in (0, 10, 11, 2559):
                self.assertIn(index / FS, seconds)
            self.assertEqual(int(counts.min()), -2048)
            self.assertEqual(int(counts.max()), 2047)

    def test_empty_recording_and_png_error(self):
        session = LiveSession()
        session.mark_demo()
        with TemporaryDirectory() as temp:
            empty_path = session.start_recording(temp)
            self.assertFalse(session.stop_recording().finish())
            self.assertFalse(empty_path.exists())

            directory = session.start_recording(temp)
            self.assertTrue(directory.name.startswith("eeg_demo_"))
            session.feed(demo_bytes(0))
            recording = session.stop_recording()
            with patch.object(recording, "_save_waveform", side_effect=OSError("test image write failure")):
                with self.assertRaises(OSError):
                    recording.finish()
            self.assertTrue(recording.csv_path.is_file())
            self.assertFalse(recording.waveform_path.exists())


class WaveTests(unittest.TestCase):
    def test_rails_stay_inside_the_plot(self):
        geom = build_wave(np.array([]), 2048, 900, 400)
        top = geom.plot_top
        bottom = geom.plot_top + geom.plot_height
        self.assertLess(top, geom.rail_pos_y)
        self.assertLess(geom.rail_pos_y, geom.zero_y)
        self.assertLess(geom.zero_y, geom.rail_neg_y)
        self.assertLess(geom.rail_neg_y, bottom)
        self.assertGreater(geom.rail_pos_y - top, 0.05 * geom.plot_height)
        self.assertGreater(bottom - geom.rail_neg_y, 0.05 * geom.plot_height)
        self.assertEqual(COUNT_RAIL, 2047.0)
        self.assertAlmostEqual(RAIL_POS, float(counts_to_estimated_uv(2047)))
        self.assertAlmostEqual(RAIL_NEG, float(counts_to_estimated_uv(-2047)))
        self.assertAlmostEqual(Y_LIMIT, float(counts_to_estimated_uv(2500)))
        self.assertGreater(Y_LIMIT, RAIL_POS)
        self.assertLess(RAIL_POS, 500)
        self.assertEqual(rail_tick_label(2047), "+450")
        self.assertEqual(rail_tick_label(-2047), "-450")
        self.assertEqual(
            f"大约 {estimated_uv_per_count():.2f} 微伏/点，估算",
            "大约 0.22 微伏/点，估算",
        )

    def test_spike_at_the_rail_is_kept(self):
        samples = np.zeros(2000, dtype=np.float64)
        samples[100] = 2047
        samples[180] = -2047
        geom = build_wave(samples, 2048, 900, 400)
        self.assertTrue(any(abs(y - geom.rail_pos_y) < 1.0 for y in geom.ys))
        self.assertTrue(any(abs(y - geom.rail_neg_y) < 1.0 for y in geom.ys))
        right = geom.plot_left + geom.plot_width
        self.assertAlmostEqual(float(geom.xs[-1]), right, delta=1.5)
        self.assertLess(float(geom.xs[0]), geom.plot_left + 0.15 * geom.plot_width)

    def test_newer_samples_stay_at_the_right(self):
        short = np.zeros(256)
        long = np.zeros(2048)
        short[-1] = 10
        long[-1] = 10
        brief = build_wave(short, 2048, 900, 400)
        full = build_wave(long, 2048, 900, 400)
        self.assertAlmostEqual(float(brief.xs[-1]), float(full.xs[-1]), delta=2.0)
        self.assertLess(float(full.xs[0]), float(brief.xs[0]) - 50)

    def test_decimate_keeps_extremes(self):
        values = np.zeros(500)
        values[250] = 2047
        values[251] = -2048
        kept = decimate_minmax(values, 40)
        chosen = values[kept]
        self.assertIn(2047, chosen)
        self.assertIn(-2048, chosen)


class SerialTests(unittest.TestCase):
    def test_settings_are_115200_8n1(self):
        settings = serial_settings()
        self.assertEqual(settings["baudrate"], 115200)
        self.assertEqual(settings["baudrate"], BAUD_RATE)
        self.assertEqual(settings["bytesize"], 8)
        self.assertEqual(settings["parity"], "N")
        self.assertEqual(settings["stopbits"], 1)
        self.assertGreater(float(settings["timeout"]), 0)
        source = (ROOT / "biai_eeg" / "serial_link.py").read_text(encoding="utf-8")
        self.assertIn("115200", source)
        self.assertIn("EIGHTBITS", source)
        self.assertIn("PARITY_NONE", source)
        self.assertNotIn("57600", source)
        self.assertNotIn(".write(", source)

    def test_sort_ports_prefers_usb_and_com(self):
        ports = sort_ports(
            [
                PortInfo("/dev/ttyS0", "builtin"),
                PortInfo("/dev/ttyUSB0", "glasses"),
                PortInfo("COM3", "USB Serial"),
            ]
        )
        self.assertEqual(ports[-1].device, "/dev/ttyS0")
        self.assertIn(ports[0].device, {"/dev/ttyUSB0", "COM3"})

    def test_list_ports_returns_a_list(self):
        ports = list_serial_ports()
        self.assertIsInstance(ports, list)
        for port in ports:
            self.assertTrue(port.device)

    def test_open_errors_are_chinese(self):
        self.assertIn("找不到", explain_open_error("COM9", FileNotFoundError(2, "missing")))
        self.assertIn("没有权限", explain_open_error("COM3", PermissionError(13, "Access is denied.")))
        self.assertIn("占用", explain_open_error("/dev/ttyUSB0", OSError(16, "Device or resource busy")))
        self.assertIn("无法打开", explain_open_error("COM1", OSError("other")))

    def test_scripted_port_stitches_a_split_stream(self):
        frame = quality_frame(0, 25) + raw_frame(100, np.full(256, 7, dtype=np.int16))
        port = _ScriptedPort([frame[:9], frame[9:40], frame[40:]])
        session = LiveSession()
        link = SerialLink(session.feed, session.fail)
        link.open("FAKE", opener=lambda _port: port)
        link.start_reading()
        self.assertTrue(_wait(lambda: session.snapshot().n_raw == 1 and session.snapshot().quality == 25))
        snap = session.snapshot()
        self.assertEqual(int(snap.samples[0]), 7)
        self.assertEqual(snap.n_crc_fail, 0)
        self.assertEqual(snap.state, "idle")
        link.stop()
        self.assertFalse(link.running)

    def test_read_error_marks_the_session(self):
        session = LiveSession()
        session.mark_connected()
        link = SerialLink(session.feed, session.fail)
        link.open("FAKE", opener=lambda _port: _BoomPort())
        link.start_reading()
        self.assertTrue(_wait(lambda: session.snapshot().state == ERROR))
        self.assertIn("重新连接", session.snapshot().error or "")
        self.assertFalse(session.snapshot().connected)
        link.stop()

    def test_failed_open_does_not_start_a_thread(self):
        link = SerialLink(lambda _data: None, lambda _message: None)

        def opener(_port):
            raise FileNotFoundError(2, "missing")

        with self.assertRaises(FileNotFoundError):
            link.open("COM9", opener=opener)
        self.assertFalse(link.running)


class GuiTests(unittest.TestCase):
    def tearDown(self):
        # Collect destroyed Tk widgets on the main thread before the next worker starts.
        gc.collect()

    def test_window_shows_quality_color_and_rails(self):
        try:
            import tkinter as tk
        except ImportError:
            self.skipTest("tkinter is not installed")
        try:
            root = tk.Tk()
        except tk.TclError as exc:
            self.skipTest(str(exc))
        from biai_eeg.gui import TEAL, LiveWindow

        window = LiveWindow(root)
        try:
            root.update_idletasks()
            root.update()
            self.assertEqual(root.title(), "BIAI 脑电")
            self.assertEqual(window.connect_btn.cget("text"), "连接")
            self.assertEqual(window.disconnect_btn.cget("text"), "断开")
            self.assertIn("无噪声", window.quality_legend.cget("text"))
            self.assertIn("有噪声", window.quality_legend.cget("text"))
            self.assertIn("未贴合", window.quality_legend.cget("text"))
            self.assertNotIn("已戴好", window.quality_legend.cget("text"))
            texts = _canvas_text(window)
            self.assertIn(rail_tick_label(2047), texts)
            self.assertIn(rail_tick_label(-2047), texts)
            self.assertNotIn("+2047", texts)
            self.assertNotIn("-2048", texts)
            self.assertEqual(window.wave_scale.cget("text"), "大约 0.22 微伏/点，估算")
            self.assertIn("假设", window.wave_title.cget("text"))
            self.assertIn("未标定", window.wave_title.cget("text"))
            self.assertIn("估算微伏", window.wave_title.cget("text"))
            self.assertEqual(len(window.canvas.find_withtag("rail")), 2)

            window.session.feed(quality_frame(0, 25))
            window.session.feed(raw_frame(100, np.zeros(256, dtype=np.int16)))
            window.refresh()
            self.assertEqual(window.quality_value.cget("text"), "25")
            self.assertEqual(window.quality_value.cget("fg"), ORANGE)
            self.assertEqual(window.quality_caption.cget("text"), "有噪声")
            self.assertIn("近乎平坦", window.wave_note.cget("text"))
            self.assertGreaterEqual(len(window.canvas.find_withtag("wave")), 1)
            self.assertNotIn("连接后显示原始波形", _canvas_text(window))

            window.session.feed(quality_frame(1000, 0, seq=2))
            window.refresh()
            self.assertEqual(window.quality_value.cget("fg"), GREEN)
            self.assertEqual(window.quality_caption.cget("text"), "无噪声")

            window.session.feed(quality_frame(2000, 200, seq=3))
            window.refresh()
            self.assertEqual(window.quality_value.cget("text"), "200")
            self.assertEqual(window.quality_value.cget("fg"), GRAY)
            self.assertEqual(window.quality_caption.cget("text"), "未贴合")

            window.session.begin("COM3")
            window.session.mark_connected()
            window.refresh()
            self.assertIn("已连接", window.badge_text.cget("text"))
            self.assertIn("COM3", window.badge_text.cget("text"))
            dot = window.dot.itemcget(window.dot.find_all()[0], "fill")
            self.assertEqual(dot.lower(), TEAL.lower())
            self.assertNotEqual(dot.lower(), GREEN.lower())
        finally:
            window.close()

    def test_demo_primes_orange_without_opening_a_port(self):
        try:
            import tkinter as tk
        except ImportError:
            self.skipTest("tkinter is not installed")
        try:
            root = tk.Tk()
        except tk.TclError as exc:
            self.skipTest(str(exc))
        from biai_eeg.gui import LiveWindow

        window = LiveWindow(root, demo=True)
        try:
            root.update_idletasks()
            snap = window.session.snapshot()
            self.assertEqual(snap.state, DEMO)
            self.assertFalse(snap.connected)
            self.assertEqual(snap.quality, 25)
            self.assertEqual(snap.appearance.color, ORANGE)
            self.assertGreater(snap.n_raw, 0)
            window.refresh()
            self.assertEqual(window.badge_text.cget("text"), "演示数据")
            self.assertIn("没有连接眼镜", window.hint.cget("text"))
            self.assertEqual(window.port_var.get(), "")
            self.assertIn("演示不使用串口", window.desc.cget("text"))
            self.assertFalse(window.connect_btn._enabled)
        finally:
            window.close()

    def test_recording_creates_default_data_dir_and_saves_on_disconnect(self):
        from biai_eeg.gui import LiveWindow

        root = self._root()
        with TemporaryDirectory() as temp, patch("biai_eeg.gui._PROJECT_ROOT", Path(temp)):
            folder = Path(temp) / "data"
            window = LiveWindow(root)
            try:
                self.assertEqual(window.data_dir, folder)
                self.assertFalse(folder.exists())
                self.assertFalse(window.record_btn._enabled)
                window.session.begin("COM3")
                window.session.mark_connected()
                window.refresh()
                self.assertTrue(window.record_btn._enabled)
                with patch("biai_eeg.gui.filedialog.askdirectory") as choose:
                    window.record_btn._activate()
                choose.assert_not_called()
                self.assertTrue(folder.is_dir())
                self.assertEqual(window.record_btn.cget("text"), "停止并保存")
                window.session.feed(demo_bytes(0))
                window.disconnect_btn._activate()
                self.assertEqual(window.record_btn.cget("text"), "正在保存…")
                self._wait_for_export(window)
                self.assertEqual(len(list(folder.iterdir())), 1)
                directory = next(folder.iterdir())
                self.assertRegex(directory.name, r"^eeg_\d{8}_\d{6}_")
                self.assertEqual({file.name for file in directory.iterdir()}, {"samples.csv", "waveform.png"})
                self.assertEqual(window.record_status.cget("text"), f"已保存 · data/{directory.name}")
                self.assertFalse(window.record_btn._enabled)
            finally:
                window.close()

    def test_playback_folder_disconnects_and_finishes_recording(self):
        from biai_eeg.gui import LiveWindow

        root = self._root()
        with TemporaryDirectory() as temp, patch("biai_eeg.playback.monotonic", return_value=100.0) as clock:
            data_dir = Path(temp) / "自定义数据"
            source = self._playback_csv(data_dir / "上一段录制")
            window = LiveWindow(root, data_dir=data_dir)
            try:
                port = _ScriptedPort([])
                window.port_var.set("COM3")
                with patch("biai_eeg.serial_link.open_serial", return_value=port):
                    window.connect_btn._activate()
                self.assertTrue(window.link.running)
                window.record_btn._activate()
                window.session.feed(demo_bytes(0))
                active_path = window.session.recording_path
                self.assertEqual(active_path.parent.parent, data_dir)
                with (
                    patch("biai_eeg.gui.filedialog.askopenfilename", return_value=str(active_path)),
                    patch("biai_eeg.gui.messagebox.showerror") as error,
                ):
                    window.playback_menu.invoke(1)
                self.assertIn("仍在录制", error.call_args.args[1])
                self.assertTrue(window.link.running)
                self.assertIsNone(window._playback)

                with patch("biai_eeg.gui.filedialog.askdirectory", return_value=str(source.parent)) as choose:
                    window.playback_menu.invoke(0)
                self.assertEqual(choose.call_args.kwargs["initialdir"], data_dir)
                self.assertFalse(window.link.running)
                self.assertFalse(port.is_open)
                self.assertIsNone(window.session.recording_path)
                self.assertFalse(window.connect_btn._enabled)
                self.assertFalse(window.record_btn._enabled)
                self._wait_for_export(window)
                self.assertTrue(active_path.with_name("waveform.png").is_file())
                self.assertFalse(window.record_btn._enabled)

                self.assertEqual(window.badge_text.cget("text"), "正在回放")
                self.assertEqual(window.quality_caption.cget("text"), "等待质量")
                self.assertEqual(window.quality_value.cget("fg"), IDLE)
                self.assertEqual(window.playback_time.cget("text"), "00:00.0 / 00:02.0")
                self.assertEqual(len(window.canvas.find_withtag("rail")), 2)
                self.assertEqual(window.canvas.type(window.canvas.find_withtag("wave")[0]), "oval")

                clock.return_value = 100.5
                window.refresh()
                self.assertEqual(window.quality_value.cget("text"), "0")
                self.assertEqual(window.quality_value.cget("fg"), GREEN)
                self.assertEqual(window.canvas.type(window.canvas.find_withtag("wave")[0]), "line")
                window.speed_combo.set("2x")
                window.speed_combo.event_generate("<<ComboboxSelected>>", when="now")
                self.assertEqual(window._playback.speed, 2.0)
                self.assertEqual(window.playback_progress.get(), 0.5)

                clock.return_value = 100.75
                window.play_btn._activate()
                self.assertEqual(window.play_btn.cget("text"), "播放")
                self.assertEqual(window.quality_value.cget("text"), "25")
                self.assertEqual(window.quality_value.cget("fg"), ORANGE)
                self.assertIn("削顶 1 点", window.wave_note.cget("text"))
                clock.return_value = 101.5
                window.refresh()
                self.assertEqual(window.playback_progress.get(), 1.0)
                window.playback_scale.set(2.0)
                self.assertEqual(window.quality_value.cget("text"), "200")
                self.assertEqual(window.quality_value.cget("fg"), GRAY)
                self.assertEqual(window.playback_time.cget("text"), "00:02.0 / 00:02.0")
                window.replay_btn._activate()
                self.assertEqual(window.playback_progress.get(), 0.0)
                self.assertEqual(window.play_btn.cget("text"), "暂停")

                window.exit_playback_btn._activate()
                self.assertIsNone(window._playback)
                self.assertTrue(window.connect_btn._enabled)
                self.assertFalse(window.record_btn._enabled)
                self.assertEqual(window.port_var.get(), "COM3")
                self.assertTrue(window.combo.instate(("!disabled",)))
            finally:
                window.close()

    def test_playback_file_errors_demo_resume_and_close(self):
        from biai_eeg.gui import LiveWindow

        root = self._root()
        with TemporaryDirectory() as temp:
            project = Path(temp)
            with patch("biai_eeg.gui._PROJECT_ROOT", project):
                window = LiveWindow(root, demo=True)
                try:
                    with patch("biai_eeg.gui.filedialog.askopenfilename", return_value="") as choose:
                        window.playback_menu.invoke(1)
                    self.assertEqual(choose.call_args.kwargs["initialdir"], project)
                    self.assertIsNone(window._playback)
                    self.assertEqual(window.badge_text.cget("text"), "演示数据")

                    path = project / "空白.csv"
                    path.touch()
                    with (
                        patch("biai_eeg.gui.filedialog.askopenfilename", return_value=str(path)),
                        patch("biai_eeg.gui.messagebox.showerror") as error,
                    ):
                        window.playback_menu.invoke(1)
                    self.assertIn("缺少列", error.call_args.args[1])
                    self.assertEqual(window.session.snapshot().state, DEMO)

                    source = self._playback_csv(project / "data" / "一次录制")
                    with patch("biai_eeg.gui.filedialog.askopenfilename", return_value=str(source)) as choose:
                        window.playback_menu.invoke(1)
                        self.assertEqual(choose.call_args.kwargs["initialdir"], project / "data")
                        self.assertIsNone(window._demo_thread)
                        self.assertFalse(window.record_btn._enabled)
                        window.exit_playback_btn._activate()
                        self.assertEqual(window.session.snapshot().state, DEMO)
                        self.assertEqual(window.quality_value.cget("fg"), ORANGE)
                        self.assertTrue(window.record_btn._enabled)
                        window.playback_menu.invoke(1)

                    window.start_polling()
                    after = window._after
                    self.assertIsNotNone(after)
                    with patch.object(root, "after_cancel", wraps=root.after_cancel) as cancel:
                        window.close()
                    cancel.assert_called_once_with(after)
                    self.assertIsNone(window._playback)
                    self.assertIsNone(window._after)
                finally:
                    window.close()

    def test_source_controls_lock_during_open_and_live_capture(self):
        from biai_eeg.gui import LiveWindow

        root = self._root()
        window = LiveWindow(root)
        serial = _ScriptedPort([])
        try:
            root.update_idletasks()
            self.assertEqual(window.serial_controls.winfo_manager(), "grid")
            self.assertEqual(window.wifi_controls.winfo_manager(), "")

            def open_serial(_port):
                self._select_source(window, "Wi-Fi")
                window._connect()
                return serial

            window.port_var.set("COM3")
            with patch("biai_eeg.serial_link.open_serial", side_effect=open_serial) as opened:
                window.connect_btn._activate()
                opened.assert_called_once_with("COM3")
            self.assertTrue(window.link.running)
            self.assertEqual(str(window.source_combo.cget("state")), "disabled")
            with patch.object(window.wifi_link, "open") as open_wifi:
                self._select_source(window, "Wi-Fi")
                window._connect()
                open_wifi.assert_not_called()
            self.assertEqual(window.source_combo.get(), "串口")
            window.disconnect_btn._activate()
            self.assertFalse(serial.is_open)

            with patch("biai_eeg.gui.local_ipv4_addresses", return_value=("192.0.2.5",)):
                self._select_source(window, "Wi-Fi")
            root.update_idletasks()
            self.assertEqual(window.serial_controls.winfo_manager(), "")
            self.assertEqual(window.wifi_controls.winfo_manager(), "grid")
            self.assertIn("192.0.2.5", window.ip_hint.cget("text"))
            self.assertEqual(window.udp_port_var.get(), "9000")
            self.assertEqual(window.connect_btn.cget("text"), "开始监听")
            self._listen_wifi(window)
            self.assertEqual(str(window.source_combo.cget("state")), "disabled")
            self.assertEqual(str(window.udp_port_entry.cget("state")), "disabled")
            with patch("biai_eeg.serial_link.open_serial") as open_com:
                self._select_source(window, "串口")
                window._connect()
                open_com.assert_not_called()
            self.assertEqual(window.source_combo.get(), "Wi-Fi")
            window.disconnect_btn._activate()
            self.assertFalse(window.wifi_link.is_open)
            self.assertEqual(str(window.source_combo.cget("state")), "readonly")
            self._select_source(window, "串口")
            self.assertEqual(window.connect_btn.cget("text"), "连接")
        finally:
            window.close()

    def test_wifi_playback_releases_listener_and_saves_recording(self):
        from biai_eeg.gui import LiveWindow
        from biai_eeg.playback import load_playback

        root = self._root()
        with TemporaryDirectory() as temp:
            data_dir = Path(temp) / "data"
            previous = self._playback_csv(data_dir / "上一段录制")
            window = LiveWindow(root, data_dir=data_dir)
            try:
                port = self._listen_wifi(window)
                self.assertIn(f"UDP {port}", window.badge_text.cget("text"))
                self.assertIn("等待数据", window.hint.cget("text"))
                self.assertTrue(window.record_btn._enabled)
                window.record_btn._activate()
                active_path = window.session.recording_path
                self._send_wifi_samples(port)
                self.assertTrue(_wait(lambda: window.session.snapshot().n_raw == 2))
                window.refresh()
                self.assertIn("127.0.0.1", window.hint.cget("text"))
                self.assertEqual(window.quality_value.cget("text"), "25")
                self.assertIn("削顶 2 点", window.wave_note.cget("text"))
                self.assertIn("序号缺口", window.metric_check_title.cget("text"))
                self.assertEqual(window.metric_check.cget("text"), "1")

                with patch("biai_eeg.gui.filedialog.askdirectory", return_value=str(previous.parent)):
                    window.playback_menu.invoke(0)
                self.assertIsNotNone(window._playback)
                self.assertFalse(window.wifi_link.is_open)
                self.assertFalse(window.wifi_link.running)
                self.assertFalse(window.record_btn._enabled)
                self.assertEqual(str(window.source_combo.cget("state")), "disabled")
                self._assert_udp_port_available(port)
                self._wait_for_export(window)
                self.assertTrue(active_path.with_name("waveform.png").is_file())
                self.assertEqual(load_playback(active_path).samples.tolist(), [2047, 3, 2, -2048])
                window.exit_playback_btn._activate()
                self.assertEqual(window.source_combo.get(), "Wi-Fi")
                self.assertEqual(str(window.source_combo.cget("state")), "readonly")
                self.assertFalse(window.wifi_link.is_open)
            finally:
                window.close()
                if window._saving is not None:
                    self._wait_for_export(window)

    def test_entering_demo_stops_wifi_and_saves_recording(self):
        from biai_eeg.gui import LiveWindow

        root = self._root()
        with TemporaryDirectory() as temp:
            window = LiveWindow(root, data_dir=temp)
            try:
                port = self._listen_wifi(window)
                window.record_btn._activate()
                active_path = window.session.recording_path
                self._send_wifi_samples(port)
                self.assertTrue(_wait(lambda: window.session.snapshot().n_raw == 2))
                window.demo_btn._activate()
                self.assertEqual(window.session.snapshot().source, DEMO)
                self.assertEqual(window.badge_text.cget("text"), "演示数据")
                self.assertEqual(str(window.source_combo.cget("state")), "disabled")
                self.assertFalse(window.wifi_link.running)
                self._assert_udp_port_available(port)
                self._wait_for_export(window)
                self.assertTrue(active_path.with_name("waveform.png").is_file())
                window.demo_btn._activate()
                self.assertIsNone(window._demo_thread)
                self.assertEqual(str(window.source_combo.cget("state")), "readonly")
                self.assertFalse(window.session.snapshot().connected)
            finally:
                window.close()
                if window._saving is not None:
                    self._wait_for_export(window)

    def test_wifi_invalid_or_occupied_ports_and_close_releases_socket(self):
        from biai_eeg.gui import LiveWindow

        root = self._root()
        temp = TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        window = LiveWindow(root, data_dir=temp.name)
        try:
            with patch("biai_eeg.gui.local_ipv4_addresses", return_value=()):
                self._select_source(window, "Wi-Fi")
            self.assertIn("本机 IPv4", window.ip_hint.cget("text"))
            self.assertIsNone(window.session.snapshot().error)
            with patch.object(window.wifi_link, "open") as opened:
                for value in ("", "0", "65536", "text"):
                    with self.subTest(port=value):
                        window.udp_port_var.set(value)
                        window.connect_btn._activate()
                        self.assertIn("1 到 65535", window.hint.cget("text"))
                        self.assertTrue(window.connect_btn._enabled)
                opened.assert_not_called()

            with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as busy:
                busy.bind(("0.0.0.0", 0))
                port = busy.getsockname()[1]
                window.udp_port_var.set(str(port))
                window.connect_btn._activate()
                self.assertIn("被占用", window.hint.cget("text"))
                self.assertFalse(window.wifi_link.is_open)
            self._listen_wifi(window, port)
            window.record_btn._activate()
            active_path = window.session.recording_path
            self._send_wifi_samples(port)
            self.assertTrue(_wait(lambda: window.session.snapshot().n_raw == 2))
            root.tk.call(root.protocol("WM_DELETE_WINDOW"))
            self.assertFalse(window.wifi_link.is_open)
            self.assertFalse(window.wifi_link.running)
            self._assert_udp_port_available(port)
            self._wait_for_export(window)
            self.assertTrue(active_path.with_name("waveform.png").is_file())
        finally:
            window.close()
            if window._saving is not None:
                self._wait_for_export(window)

    @staticmethod
    def _select_source(window, label):
        window.source_combo.set(label)
        window.source_combo.event_generate("<<ComboboxSelected>>", when="now")

    def _listen_wifi(self, window, port=None):
        self._select_source(window, "Wi-Fi")
        if port is None:
            with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as reserve:
                reserve.bind(("0.0.0.0", 0))
                port = reserve.getsockname()[1]
        window.udp_port_var.set(str(port))
        window.connect_btn._activate()
        self.assertTrue(window.wifi_link.running, window.hint.cget("text"))
        self.assertFalse(window.link.is_open)
        return port

    @staticmethod
    def _send_wifi_samples(port):
        with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as sender:
            for packet in (
                {"type": "result", "seq": 1, "tick": 0, "quality": 25},
                {"type": "raw", "seq": 1, "tick": 0, "samples": [2047, 3]},
                {"type": "raw", "seq": 3, "tick": 5, "samples": [2, -2048]},
            ):
                sender.sendto(json.dumps(packet).encode("utf-8"), ("127.0.0.1", port))

    @staticmethod
    def _assert_udp_port_available(port):
        with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as receiver:
            receiver.bind(("0.0.0.0", port))

    def _root(self):
        try:
            import tkinter as tk
        except ImportError:
            self.skipTest("tkinter is not installed")
        try:
            return tk.Tk()
        except tk.TclError as exc:
            self.skipTest(str(exc))

    def _wait_for_export(self, window):
        def export_done():
            window.root.update()
            return window._saving is None

        self.assertTrue(_wait(export_done, 5))

    @staticmethod
    def _playback_csv(directory):
        directory.mkdir(parents=True)
        path = directory / "samples.csv"
        with path.open("w", encoding="utf-8-sig", newline="") as handle:
            writer = csv.writer(handle)
            writer.writerow(("相对秒", "原始码值", "最近质量"))
            writer.writerows(((0, -100, ""), (0.5, 80, 0), (1.0, 2047, 25), (2.0, -100, 200)))
        return path


class PackagingTests(unittest.TestCase):
    def test_gui_module_parses(self):
        import ast

        for name in ("biai_eeg/gui.py", "biai_eeg/playback.py", "live_gui.py"):
            path = ROOT / name
            ast.parse(path.read_text(encoding="utf-8"), filename=name)

    def test_help_does_not_open_a_window(self):
        proc = subprocess.run(
            [sys.executable, str(ROOT / "live_gui.py"), "--help"],
            capture_output=True,
            text=True,
            encoding="utf-8",
            check=False,
        )
        self.assertEqual(proc.returncode, 0, proc.stderr)
        self.assertIn("演示", proc.stdout)
        self.assertIn("--demo", proc.stdout)
        self.assertIn("Wi-Fi (UDP)", proc.stdout)

    def test_readme_and_windows_launcher(self):
        readme = (ROOT / "README.md").read_text(encoding="utf-8")
        for phrase in (
            "python live_gui.py",
            "live.bat",
            "`.venv`",
            "115200",
            "8N1",
            "--demo",
            "python analyze.py",
            "有噪声",
            "未贴合",
            "data/",
            "打开录制文件夹",
            "打开 CSV 文件",
            "PcDebugTargetReceiver",
            "New-NetFirewallRule",
        ):
            self.assertIn(phrase, readme)
        self.assertIn("57600", readme)
        bat = (ROOT / "live.bat").read_bytes()
        self.assertIn(b"\r\n", bat)
        self.assertNotIn(b"\n", bat.replace(b"\r\n", b""))
        self.assertTrue(all(byte < 128 for byte in bat), "live.bat must contain only ASCII bytes")
        text = bat.decode("ascii")
        self.assertIn("live_gui.py", text)
        self.assertIn('pip install -r "%~dp0requirements.txt"', text)
        self.assertIn('import sys; sys.exit(sys.version_info[0] != 3)', text)
        self.assertIn("import tkinter", text)
        self.assertIn("import numpy, matplotlib, serial", text)
        self.assertIn("ensurepip --upgrade", text)
        self.assertIn("Add python.exe to PATH", text)
        self.assertNotIn("57600", text)
        self.assertNotIn("/workspace", text)

    @unittest.skipUnless(sys.platform == "win32", "requires Windows cmd.exe")
    def test_windows_launcher_reports_missing_python_on_default_and_chinese_code_pages(self):
        with TemporaryDirectory() as temp:
            directory = Path(temp)
            env = self._launcher_environment(directory)
            for code_page in (None, 936):
                with self.subTest(code_page=code_page):
                    proc = self._run_launcher(directory, env, code_page=code_page)
                    self.assertEqual(proc.returncode, 1, proc.stdout)
                    self.assertIn(b"No usable Python 3 installation was found.", proc.stdout)
                    self.assertIn(b"https://www.python.org/downloads/windows/", proc.stdout)
                    self.assertNotIn(b"is not recognized", proc.stdout.lower())

    @unittest.skipUnless(sys.platform == "win32", "requires Windows cmd.exe")
    def test_windows_launcher_finds_python_in_installation_directories(self):
        import venv

        installs = (
            ("LOCALAPPDATA", Path("Programs/Python/Python312")),
            ("EEG_TEST_PROGRAMFILES", Path("Python312")),
            ("APPDATA", Path("uv/python/cpython-3.12-windows-x86_64-none")),
            ("USERPROFILE", Path("miniconda3")),
            ("USERPROFILE", Path("anaconda3")),
        )
        with TemporaryDirectory(prefix="eeg launcher ") as temp:
            directory = Path(temp)
            self._write_launcher_fixture(directory)

            env = self._launcher_environment(directory)
            venv_dir = directory / "test interpreter"
            venv.EnvBuilder(with_pip=False).create(venv_dir)
            venv_python = venv_dir / "Scripts" / "python.exe"
            for variable, relative in installs:
                with self.subTest(location=relative):
                    install_dir = Path(env[variable]) / relative
                    install_dir.mkdir(parents=True)
                    interpreter = install_dir / "python.exe"
                    shutil.copyfile(venv_python, interpreter)
                    shutil.copyfile(venv_dir / "pyvenv.cfg", install_dir / "pyvenv.cfg")
                    try:
                        proc = self._run_launcher(directory, env, code_page=936)
                    finally:
                        interpreter.unlink()
                    self._assert_launcher_interpreter(proc, interpreter)
                    self.assertFalse((directory / ".venv").exists())

    @unittest.skipUnless(sys.platform == "win32", "requires Windows cmd.exe")
    def test_windows_launcher_creates_and_reuses_project_venv(self):
        import venv

        with TemporaryDirectory(prefix="eeg launcher ") as temp:
            directory = Path(temp)
            self._write_launcher_fixture(directory, with_dependencies=False)
            (directory / "requirements.txt").touch()
            # An offline pip stand-in rejects commands outside the project .venv.
            (directory / "pip.py").write_text(
                "import sys\n"
                "from pathlib import Path\n"
                "project = Path.cwd()\n"
                "if Path(sys.prefix) != project / '.venv':\n"
                "    raise SystemExit('externally-managed-environment')\n"
                "if sys.argv[1:] == ['install', '-r', str(project / 'requirements.txt')]:\n"
                "    (project / 'serial/tools/list_ports.py').touch()\n"
                "elif sys.argv[1:] != ['--version']:\n"
                "    raise SystemExit(f'Unexpected pip command: {sys.argv[1:]}')\n",
                encoding="ascii",
            )
            env = self._launcher_environment(directory)
            bootstrap = directory / "bootstrap Python"
            venv.EnvBuilder(with_pip=False).create(bootstrap)
            env["PATH"] = os.pathsep.join((str(bootstrap / "Scripts"), env["PATH"]))
            local_python = directory / ".venv" / "Scripts" / "python.exe"

            self.assertFalse(local_python.exists())
            first = self._run_launcher(directory, env, code_page=936)
            self._assert_launcher_interpreter(first, local_python)
            self.assertTrue(local_python.is_file())
            self.assertIn(b"Creating the project virtual environment", first.stdout)
            self.assertIn(b"Installing dependencies in .venv", first.stdout)

            second = self._run_launcher(directory, env, code_page=936)
            self._assert_launcher_interpreter(second, local_python)
            self.assertNotIn(b"Creating the project virtual environment", second.stdout)
            self.assertNotIn(b"Installing dependencies in .venv", second.stdout)

            (directory / "serial/tools/list_ports.py").unlink()
            retry = self._run_launcher(directory, env, code_page=936)
            self._assert_launcher_interpreter(retry, local_python)
            self.assertNotIn(b"Creating the project virtual environment", retry.stdout)
            self.assertIn(b"Installing dependencies in .venv", retry.stdout)

    @staticmethod
    def _write_launcher_fixture(directory, *, with_dependencies=True):
        (directory / "live_gui.py").write_text(
            "import sys\nprint(sys.executable)\nprint(sys.argv[1:])\n", encoding="ascii",
        )
        # The launcher tests run offline with controlled imports regardless of which
        # libraries are installed in the test runner's base Python.
        serial_tools = directory / "serial" / "tools"
        serial_tools.mkdir(parents=True)
        for module in ("tkinter.py", "numpy.py", "matplotlib.py", "serial/__init__.py"):
            (directory / module).touch()
        if with_dependencies:
            (serial_tools / "list_ports.py").touch()

    def _assert_launcher_interpreter(self, proc, interpreter):
        self.assertEqual(proc.returncode, 0, proc.stdout)
        lines = proc.stdout.decode("utf-8").splitlines()
        self.assertGreaterEqual(len(lines), 2, proc.stdout)
        self.assertEqual(Path(lines[-2]), interpreter)
        self.assertEqual(lines[-1], "['--help']")

    @staticmethod
    def _launcher_environment(directory):
        env = os.environ.copy()
        for name in tuple(env):
            if name.upper().startswith("PYTHON") or name.upper() in {"PATH", "VIRTUAL_ENV", "PATHEXT"}:
                del env[name]
        env["PATH"] = str(Path(env["SYSTEMROOT"]) / "System32")
        env["PATHEXT"] = ".COM;.EXE;.BAT;.CMD"
        for name in ("LOCALAPPDATA", "EEG_TEST_PROGRAMFILES", "APPDATA", "USERPROFILE"):
            env[name] = str(directory / f"test {name}")
        return env

    @staticmethod
    def _run_launcher(directory, env, *, code_page):
        shutil.copyfile(ROOT / "live.bat", directory / "live.bat")
        startup = subprocess.STARTUPINFO()
        startup.dwFlags |= subprocess.STARTF_USESHOWWINDOW
        startup.wShowWindow = subprocess.SW_HIDE
        # Set ProgramFiles inside cmd.exe, which starts with the Windows default.
        commands = ["@echo off", 'set "ProgramFiles=%EEG_TEST_PROGRAMFILES%"']
        if code_page is not None:
            commands.append(f"chcp {code_page} >nul || exit /b 2")
        commands.append('call "%~dp0live.bat" --help')
        driver = directory / "run-launcher.bat"
        driver.write_bytes(("\r\n".join(commands) + "\r\n").encode("ascii"))
        cmd = Path(env["SYSTEMROOT"]) / "System32" / "cmd.exe"
        return subprocess.run(
            [str(cmd), "/d", "/c", str(driver)],
            cwd=directory, env=env, stdin=subprocess.DEVNULL, stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
            startupinfo=startup, creationflags=subprocess.CREATE_NEW_CONSOLE, timeout=45, check=False,
        )

    def test_sources_do_not_call_midrange_quality_good(self):
        files = list((ROOT / "biai_eeg").rglob("*.py"))
        files.extend([ROOT / "live_gui.py", ROOT / "README.md", ROOT / "live.bat"])
        blob = "\n".join(path.read_text(encoding="utf-8") for path in files)
        for phrase in ("已戴好", "佩戴良好", "佩戴正常", "0.2197"):
            self.assertNotIn(phrase, blob)
        gui = (ROOT / "biai_eeg" / "gui.py").read_text(encoding="utf-8")
        self.assertNotIn(GREEN, gui)
        self.assertNotIn("57600", gui)


def _canvas_text(window) -> list[str]:
    canvas = window.canvas
    texts: list[str] = []
    for item in canvas.find_withtag("dyn"):
        if canvas.type(item) == "text":
            texts.append(canvas.itemcget(item, "text"))
    return texts


def _wait(predicate, seconds: float = 2.0) -> bool:
    deadline = time.monotonic() + seconds
    while time.monotonic() < deadline:
        if predicate():
            return True
        time.sleep(0.02)
    return False


class _ScriptedPort:
    def __init__(self, chunks: list[bytes]) -> None:
        self._chunks = list(chunks)
        self._closed = threading.Event()
        self.is_open = True

    def read(self, _size: int = 1) -> bytes:
        if self._closed.is_set():
            raise OSError("closed")
        if self._chunks:
            return self._chunks.pop(0)
        if self._closed.wait(0.02):
            raise OSError("closed")
        return b""

    def close(self) -> None:
        self.is_open = False
        self._closed.set()


class _BoomPort:
    def __init__(self) -> None:
        self.is_open = True

    def read(self, _size: int = 1) -> bytes:
        raise OSError("unplugged")

    def close(self) -> None:
        self.is_open = False


if __name__ == "__main__":
    unittest.main()
