#!/usr/bin/env python3
# SPDX-License-Identifier: LicenseRef-Taku-OS-Internal
"""Exercise production stream policy and shared YUV geometry."""
from pathlib import Path
import os
import subprocess
import tempfile

HERE = Path(__file__).resolve().parent
PIPELINE = HERE.parents[1]
NATIVE = PIPELINE / "ai-effect/native"


def main():
    with tempfile.TemporaryDirectory(prefix="taku-pixel-policy-") as directory:
        stage = Path(directory)
        executable = stage / "stream-policy-test"
        subprocess.run([os.environ.get("CXX", "clang++"), "-std=c++17", "-Wall", "-Wextra", "-Werror",
                        "-g", "-O1", "-fsanitize=address,undefined", "-fno-omit-frame-pointer",
                        "-I" + str(HERE), "-I" + str(NATIVE),
                        str(HERE / "tests/stream_policy_test.cpp"), "-o", str(executable)], check=True)
        subprocess.run([str(executable)], check=True, timeout=30)


if __name__ == "__main__":
    main()
