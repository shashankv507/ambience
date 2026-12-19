"""Smoke test of the CLI workflow used for real-world validation (PLAN_001 task 0.12)."""
import json
import subprocess
import sys
from pathlib import Path

import pytest

ROOT = Path(__file__).resolve().parents[1]


def run(*args):
    subprocess.run([sys.executable, *map(str, args)], check=True, cwd=ROOT, capture_output=True)


@pytest.mark.slow
def test_cli_workflow(tmp_path):
    run("scripts/make_sweep.py", tmp_path / "sweep.wav", "--duration", "2", "--post-silence", "1.5")
    run("scripts/simulate.py", tmp_path / "sweep.json", tmp_path / "sim", "--positions", "2")
    run("scripts/analyze.py", tmp_path / "sweep.json", tmp_path / "sim/pos1.wav", tmp_path / "sim/pos2.wav",
        "--out", tmp_path / "report")
    for name in ("report.txt", "profile.json", "correction_apo.txt", "correction_rew.txt", "android_bands.json"):
        assert (tmp_path / "report" / name).stat().st_size > 0
    assert json.loads((tmp_path / "report/profile.json").read_text())["kind"] == "room_profile"
    run("scripts/export_golden.py", tmp_path / "golden")
    assert len(json.loads((tmp_path / "golden/filters.json").read_text())["cases"]) > 10
