#!/usr/bin/env python3
"""
PixelPlayer DJ Mashup Studio (Fedora / Linux Companion)
Creates real vocal-over-instrumental mashups from 2 local tracks using pre-trained
Demucs (htdemucs) + ffmpeg tempo-matching, saving the ready-to-mix track into your Music folder.

Usage:
  python3 dj_mashup_studio.py --vocals-track songA.mp3 --beat-track songB.mp3 --out mashup.mp3 [--tempo-ratio 1.02]
"""
from __future__ import annotations

import argparse
import shutil
import subprocess
import tempfile
from pathlib import Path


def run_cmd(cmd: list[str]) -> None:
    print(">>", " ".join(cmd))
    subprocess.run(cmd, check=True)


def separate_two_stems(audio_path: Path, out_dir: Path) -> tuple[Path, Path]:
    if not shutil.which("demucs"):
        raise RuntimeError("Install Demucs first: pip install demucs")
    run_cmd(
        [
            "demucs",
            "--two-stems=vocals",
            "-n",
            "htdemucs",
            "-o",
            str(out_dir),
            str(audio_path),
        ]
    )
    stem_dir = out_dir / "htdemucs" / audio_path.stem
    return stem_dir / "vocals.wav", stem_dir / "no_vocals.wav"


def render_mashup(
    vocals_track: Path,
    beat_track: Path,
    out_path: Path,
    tempo_ratio: float = 1.0,
) -> None:
    if not shutil.which("ffmpeg"):
        raise RuntimeError("ffmpeg is required")
    clamped_ratio = max(0.85, min(1.18, tempo_ratio))
    with tempfile.TemporaryDirectory(prefix="pixelplay_mashup_") as tmp:
        tmp_path = Path(tmp)
        vocals_wav, _ = separate_two_stems(vocals_track, tmp_path / "a")
        _, beat_wav = separate_two_stems(beat_track, tmp_path / "b")

        filter_complex = (
            f"[0:a]atempo={clamped_ratio:.4f},volume=1.08[v];"
            f"[1:a]volume=0.95[b];"
            f"[v][b]amix=inputs=2:duration=shortest:dropout_transition=3,alimiter=limit=0.95[out]"
        )
        run_cmd(
            [
                "ffmpeg",
                "-y",
                "-i",
                str(vocals_wav),
                "-i",
                str(beat_wav),
                "-filter_complex",
                filter_complex,
                "-map",
                "[out]",
                "-b:a",
                "320k",
                str(out_path),
            ]
        )
    print(f"Mashup saved to: {out_path}")


def main() -> None:
    parser = argparse.ArgumentParser(description="PixelPlayer AI DJ Mashup Studio (Demucs + ffmpeg)")
    parser.add_argument("--vocals-track", required=True, type=Path, help="Local track to extract vocals from")
    parser.add_argument("--beat-track", required=True, type=Path, help="Local track to extract instrumental beat from")
    parser.add_argument("--out", required=True, type=Path, help="Output mashup audio file (.mp3 or .flac)")
    parser.add_argument("--tempo-ratio", type=float, default=1.0, help="Vocals tempo multiplier (0.85..1.18)")
    args = parser.parse_args()
    render_mashup(args.vocals_track, args.beat_track, args.out, args.tempo_ratio)


if __name__ == "__main__":
    main()
