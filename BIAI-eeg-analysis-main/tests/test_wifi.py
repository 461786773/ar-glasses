"""BCI UDP decoding, listener lifecycle, and recording round-trip tests."""

from __future__ import annotations

import csv
import errno
import json
import socket
import threading
import unittest
from tempfile import TemporaryDirectory
from unittest.mock import Mock, patch

import numpy as np
from matplotlib.axes import Axes

from biai_eeg.live import WIFI, LiveSession
from biai_eeg.playback import Playback, load_playback
from biai_eeg.stream import QualityFrame, RawFrame
from biai_eeg.wifi_link import (
    DEFAULT_UDP_HOST,
    WifiLink,
    _SequenceTracker,
    explain_listen_error,
    local_ipv4_addresses,
    parse_udp_datagram,
    parse_udp_port,
)


def datagram(kind: str, seq: int = 1, tick: int = 500, **fields) -> bytes:
    return json.dumps({"type": kind, "seq": seq, "tick": tick, **fields}).encode("utf-8")


class WifiDecodeTests(unittest.TestCase):
    def test_result_uses_quality_independently_of_other_fields(self):
        packet = parse_udp_datagram(datagram("result", 573, 2200, quality=0, emotion=25, valid=False))
        self.assertEqual(packet.kind, "result")
        self.assertEqual(packet.frame, QualityFrame(2200, 0, 573))

    def test_result_without_usable_quality_still_has_a_sequence(self):
        for quality in (None, False, 25.0, "25", -1, 256):
            with self.subTest(quality=quality):
                packet = parse_udp_datagram(datagram("result", 15, quality=quality))
                self.assertEqual(packet.seq, 15)
                self.assertIsNone(packet.frame)

    def test_raw_filters_samples_and_uses_the_recording_count_format(self):
        values = [-32768, 2047, 8.75, -5.5, 32767, "7", None, True, [], float("nan"), float("inf"), 10**350]
        packet = parse_udp_datagram(datagram("raw", 519, 2200, samples=values))
        self.assertIsInstance(packet.frame, RawFrame)
        self.assertEqual((packet.frame.tick_ms, packet.frame.seq), (2200, 519))
        self.assertEqual(packet.frame.samples.tolist(), [-32768, 2047, 8, -5, 32767])
        capped = parse_udp_datagram(datagram("raw", rate=512, samples=list(range(300))))
        self.assertEqual(capped.frame.samples.tolist(), list(range(256)))

    def test_empty_or_unusable_raw_payload_keeps_header_only(self):
        for values in ([], ["1", {}, None, False], None, "1,2", {"0": 1}):
            with self.subTest(samples=values):
                packet = parse_udp_datagram(datagram("raw", samples=values))
                self.assertEqual(packet.kind, "raw")
                self.assertIsNone(packet.frame)
        self.assertIsNone(parse_udp_datagram(datagram("raw", rate=256, samples=[7])).frame)

    def test_ignores_invalid_datagram_headers_and_json(self):
        for data in (
            b"", b"\xff", b"{", b"[]", b"null", b"true", b'"text"',
            b'{"type":[]}', b'{"type":{}}', datagram("unknown"),
            datagram("raw", seq=True), datagram("result", tick="120"),
            datagram("result", seq=10**200), b"[" * 1100 + b"]" * 1100,
        ):
            with self.subTest(data=data[:80]):
                self.assertIsNone(parse_udp_datagram(data))

    def test_sequence_gaps_are_per_type_and_ignore_duplicates_and_late_packets(self):
        tracker = _SequenceTracker()
        first = ("192.0.2.1", 12345)
        second = ("192.0.2.2", 12346)
        for kind, seq in (("raw", 100), ("result", 1), ("raw", 104), ("raw", 102), ("raw", 104),
                          ("raw", 105), ("result", 4), ("result", 5)):
            stats = tracker.observe(parse_udp_datagram(datagram(kind, seq)), first)
        self.assertEqual((stats.sender, stats.raw_lost, stats.result_lost, stats.lost), (first, 3, 2, 5))
        self.assertEqual((stats.raw_packets, stats.result_packets), (5, 3))
        stats = tracker.observe(parse_udp_datagram(datagram("raw", 200)), second)
        self.assertEqual((stats.sender, stats.lost), (second, 5))
        stats = tracker.observe(parse_udp_datagram(datagram("raw", 202)), second)
        self.assertEqual(stats.raw_lost, 4)


class WifiLinkTests(unittest.TestCase):
    def test_port_validation_and_error_hints(self):
        self.assertEqual([parse_udp_port(text) for text in ("1", " 9000 ", "65535")], [1, 9000, 65535])
        for text in ("", "0", "-1", "65536", "9_000", "9.0", "text"):
            with self.subTest(text=text), self.assertRaisesRegex(ValueError, "1 到 65535"):
                parse_udp_port(text)
        self.assertIn("9000 已被占用", explain_listen_error(9000, OSError(errno.EADDRINUSE, "busy")))
        self.assertIn("没有权限", explain_listen_error(9000, PermissionError(errno.EACCES, "denied")))
        self.assertIn("1 到 65535", explain_listen_error(-1, OverflowError()))

    def test_ipv4_hints_exclude_loopback_and_fail_quietly(self):
        results = [
            (socket.AF_INET, socket.SOCK_DGRAM, 0, "", (ip, 0))
            for ip in ("127.0.0.1", "192.0.2.1", "192.0.2.1", "0.0.0.0", "192.0.2.2")
        ]
        with patch("biai_eeg.wifi_link.socket.getaddrinfo", return_value=results):
            self.assertEqual(local_ipv4_addresses(), ("192.0.2.1", "192.0.2.2"))
        with patch("biai_eeg.wifi_link.socket.getaddrinfo", side_effect=OSError):
            self.assertEqual(local_ipv4_addresses(), ())

    def test_receive_buffer_fallback_and_stop_before_reader_starts(self):
        link = WifiLink(Mock(), Mock())
        self.addCleanup(link.stop)
        with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as real_socket:
            receiver = Mock(wraps=real_socket)

            def refuse_buffer(level, option, value):
                if option == socket.SO_RCVBUF:
                    raise OSError("refused buffer size")
                real_socket.setsockopt(level, option, value)

            receiver.setsockopt.side_effect = refuse_buffer
            with patch("biai_eeg.wifi_link.socket.socket", return_value=receiver):
                endpoint = link.open(0)
            self.assertTrue(link.is_open)
            self.assertEqual(endpoint[0], DEFAULT_UDP_HOST)
            receiver.setsockopt.assert_any_call(socket.SOL_SOCKET, socket.SO_RCVBUF, 4 * 1024 * 1024)
            with self.assertRaises(RuntimeError):
                link.open(0)
            link.stop()
            self.assertFalse(link.running)
            self.assertFalse(link.is_open)
        with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as next_receiver:
            next_receiver.bind(endpoint)

    def test_loopback_records_labeled_waveform_and_loads_playback(self):
        session = LiveSession()
        delivered = threading.Event()
        errors = Mock()
        owner = threading.get_ident()
        callback_threads = set()

        def receive(frames, stats, size):
            callback_threads.add(threading.get_ident())
            session.feed_frames(frames, stats, size)
            if stats.raw_packets == 2:
                delivered.set()

        link = WifiLink(receive, errors)
        self.addCleanup(link.stop)
        endpoint = link.open(0, host="127.0.0.1")
        session.begin(source=WIFI, listen_endpoint=endpoint)
        session.mark_connected()
        with TemporaryDirectory() as temp, socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as sender:
            sender.bind(("127.0.0.1", 0))
            directory = session.start_recording(temp)
            try:
                link.start_reading()
                for data in (
                    b"\xff", b"[]", datagram("other"), datagram("result", 21, quality=25),
                    datagram("result", 23, quality=None), datagram("raw", 99, samples=[-2048, 2]),
                    datagram("raw", 102, tick=750, rate=512, samples=[100, 2047]),
                ):
                    sender.sendto(data, endpoint)
                self.assertTrue(delivered.wait(2), "UDP receiver did not deliver both raw frames")
            finally:
                link.stop()
                recording = session.stop_recording()
                with (
                    patch("biai_eeg.recording.find_cjk_font", return_value=None),
                    patch.object(Axes, "set_title", autospec=True, side_effect=Axes.set_title) as title,
                ):
                    saved = recording.finish()
            self.assertTrue(saved)
            self.assertTrue(any(call.args[1].startswith("Wi-Fi EEG waveform") for call in title.call_args_list))
            self.assertTrue((directory / "waveform.png").read_bytes().startswith(b"\x89PNG"))
            self.assertEqual(len(callback_threads), 1)
            self.assertNotIn(owner, callback_threads)
            errors.assert_not_called()
            self.assertFalse(link.running)
            self.assertFalse(link.is_open)
            snap = session.snapshot()
            self.assertEqual((snap.source, snap.listen_endpoint, snap.capacity), (WIFI, endpoint, 2048))
            self.assertEqual((snap.n_quality, snap.n_raw, snap.n_clip), (1, 2, 2))
            self.assertEqual((snap.udp_stats.result_lost, snap.udp_stats.raw_lost), (1, 2))
            self.assertEqual(snap.udp_stats.sender, sender.getsockname())
            self.assertEqual(snap.quality, 25)
            np.testing.assert_array_equal(snap.samples, [-2048, 2, 100, 2047])

            with (directory / "samples.csv").open(encoding="utf-8-sig", newline="") as handle:
                rows = list(csv.DictReader(handle))
            self.assertEqual({row["来源"] for row in rows}, {"Wi-Fi"})
            self.assertEqual([int(row["设备时间戳(ms)"]) for row in rows], [500, 500, 750, 750])
            self.assertEqual([int(row["帧序号"]) for row in rows], [99, 99, 102, 102])
            data = load_playback(directory)
            np.testing.assert_allclose(data.seconds, np.arange(4) / 512)
            playback = Playback(data)
            playback.seek(playback.duration)
            played = playback.snapshot()
            self.assertEqual(played.quality, 25)
            self.assertEqual(played.n_clip, 2)
            np.testing.assert_array_equal(played.samples, snap.samples)


if __name__ == "__main__":
    unittest.main()
