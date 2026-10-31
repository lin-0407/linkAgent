"""成片质量门：把「能不能发」变成可判定的结果，而不是靠肉眼看。

输入是渲染器实际用的时间码契约与产出的 MP4，输出是问题清单。
规则只做能客观测量的部分：字幕可读性、画面是否长时间静止、开头是否毫无变化。
字体与排版的问题留给模板静态检查，这里不重复判断。
"""

from __future__ import annotations

import json
import subprocess
import tempfile
from dataclasses import dataclass
from pathlib import Path

import numpy as np
from PIL import Image

# 字幕短边占比下限。720p 下约 30px，低于这个值在手机屏幕上基本看不清。
TEXT_FLOOR_RATIO = 0.042
# 中文舒适阅读速度上限（字/秒）。
MAX_READING_SPEED = 9.0
# 连续静止超过该时长视为死镜头。
MAX_STATIC_MS = 3000
# 网格内平均像素差低于该值即认为这一块画面没动。用局部而不是全帧平均，
# 否则 8px 的小元素移动会被整帧摊薄成"没有变化"。
STATIC_DIFF = 3.0
# 计算差异前统一缩到该尺寸，避免逐帧解码大图。
SAMPLE_SIZE = (320, 180)
# 画面切成的网格，取变化最大的格子判断是否"有事件"。
GRID = (8, 8)


@dataclass(frozen=True)
class Issue:
    code: str
    message: str
    severity: str = "warn"

    def as_dict(self) -> dict:
        return {"code": self.code, "message": self.message, "severity": self.severity}


def review_contract(contract: dict) -> list[Issue]:
    """只看契约就能判定的问题：字幕太小、单句读不完。"""
    issues: list[Issue] = []
    video = contract.get("video") or {}
    height = int(video.get("height") or 0)
    size = int((contract.get("tokens") or {}).get("fonts", {}).get("subtitle")
               or video.get("subtitleFontSize") or 0)
    floor = round(height * TEXT_FLOOR_RATIO)
    if height and size and size < floor:
        issues.append(Issue(
            "text_below_floor",
            f"字幕 {size}px 低于短边 {height}px 的 {TEXT_FLOOR_RATIO:.1%} 下限（约 {floor}px）",
            "error"))

    for scene in contract.get("scenes") or []:
        for sentence in scene.get("sentences") or []:
            span = int(sentence.get("endMs", 0)) - int(sentence.get("startMs", 0))
            chars = int(sentence.get("chars") or len(sentence.get("text") or ""))
            if span <= 0 or chars <= 0:
                continue
            speed = chars / (span / 1000)
            if speed > MAX_READING_SPEED:
                issues.append(Issue(
                    "line_unread",
                    f"「{_short(sentence.get('text'))}」每秒 {speed:.1f} 字，超过 {MAX_READING_SPEED:g} 字/秒",
                    "error"))
    return issues


def review_video(video: Path, ffmpeg: str = "ffmpeg") -> list[Issue]:
    """只看画面就能判定的问题：长时间静止、开头没有变化。"""
    diffs = _frame_diffs(Path(video), ffmpeg)
    if not diffs:
        return [Issue("video_unreadable", "无法从成片解码出帧，先确认编码结果", "error")]

    issues: list[Issue] = []
    if diffs[0] < STATIC_DIFF:
        issues.append(Issue("first_frame_static", "开头半秒画面没有变化，观众第一眼会以为没播", "warn"))

    longest = run = 0
    for value in diffs:
        run = run + 1 if value < STATIC_DIFF else 0
        longest = max(longest, run)
    static_ms = longest * _sample_interval_ms()
    if static_ms > MAX_STATIC_MS:
        issues.append(Issue(
            "dead_stretch",
            f"有 {static_ms / 1000:.1f} 秒画面几乎没有变化，超过 {MAX_STATIC_MS / 1000:.0f} 秒",
            "error"))
    return issues


def review(video: Path, contract: dict, ffmpeg: str = "ffmpeg") -> dict:
    issues = review_contract(contract) + review_video(video, ffmpeg)
    return {
        "video": str(video),
        "passed": not any(issue.severity == "error" for issue in issues),
        "issues": [issue.as_dict() for issue in issues],
    }


def _sample_interval_ms() -> float:
    return 500.0


def _frame_diffs(video: Path, ffmpeg: str) -> list[float]:
    with tempfile.TemporaryDirectory(prefix="quality-") as work:
        pattern = str(Path(work) / "f%04d.png")
        command = [ffmpeg, "-hide_banner", "-v", "error", "-i", str(video),
                   "-vf", f"fps=2,scale={SAMPLE_SIZE[0]}:{SAMPLE_SIZE[1]}", pattern]
        try:
            subprocess.run(command, check=True, capture_output=True, timeout=120)
        except (subprocess.SubprocessError, FileNotFoundError):
            return []
        frames = sorted(Path(work).glob("f*.png"))
        if len(frames) < 2:
            return []
        diffs: list[float] = []
        previous = None
        for frame in frames:
            with Image.open(frame) as image:
                current = image.convert("RGB")
            if previous is not None:
                diffs.append(_peak_cell_change(previous, current))
                previous.close()
            previous = current
        if previous is not None:
            previous.close()
        return diffs


def _peak_cell_change(previous: Image.Image, current: Image.Image) -> float:
    """返回网格中变化最大的那一块的平均像素差，避免小范围运动被整帧平均掉。"""
    left = np.asarray(previous, dtype=np.int16)
    right = np.asarray(current, dtype=np.int16)
    delta = np.abs(left - right).mean(axis=2)
    rows, columns = GRID
    height, width = delta.shape[0] // rows, delta.shape[1] // columns
    cells = delta[:rows * height, :columns * width].reshape(rows, height, columns, width).mean(axis=(1, 3))
    return float(cells.max())


def _short(text: str | None, limit: int = 18) -> str:
    if not text:
        return ""
    return text if len(text) <= limit else text[:limit] + "…"


def main() -> int:
    import argparse

    parser = argparse.ArgumentParser(description="成片质量门")
    parser.add_argument("video")
    parser.add_argument("contract")
    parser.add_argument("--ffmpeg", default="ffmpeg")
    args = parser.parse_args()

    contract = json.loads(Path(args.contract).read_text(encoding="utf-8"))
    result = review(Path(args.video), contract, args.ffmpeg)
    print(json.dumps(result, ensure_ascii=False, indent=2))
    return 0 if result["passed"] else 1


if __name__ == "__main__":
    raise SystemExit(main())
