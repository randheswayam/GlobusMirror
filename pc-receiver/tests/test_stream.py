# SPDX-License-Identifier: GPL-3.0-only
# Copyright (C) 2026 TAN GLOBUS AI
import subprocess
import sys
import unittest
from pathlib import Path


class StreamIntegrationTest(unittest.TestCase):
    def test_full_streaming_session(self):
        script = Path(__file__).with_name("stream_integration.py")
        r = subprocess.run([sys.executable, str(script)], capture_output=True, text=True, timeout=240)
        self.assertEqual(r.returncode, 0, msg=r.stdout[-3000:] + r.stderr[-2000:])


if __name__ == "__main__":
    unittest.main()
