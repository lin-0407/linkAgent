"""出片前的节奏与可读性自检。

规则来自 HyperFrames 的 craft 检查（dead_stretch / line_unread / text_below_floor /
first_frame_empty / film_silent），这里按固定工程的实际数据重写：只产出警告，
不改画面、不阻断渲染——真正的取舍交给作者。
"""

MAX_STATIC_MS = 3000
MIN_FIRST_FRAME_MS = 0
CHARS_PER_SECOND = 9.0
TEXT_FLOOR_RATIO = 0.026
SILENT_FILM_MS = 15000


def review(project):
    warnings = []
    document = project.document
    scenes = document["scenes"]
    cues = document["subtitles"]
    fps = project.fps
    total_ms = project.duration_ms

    def moving(scene):
        # 有实拍片段、AI 片段或图片的场景，画面本身在变化，不算死镜头。
        return "clip" in scene or bool(scene.get("imageAssetId")) or scene["layout"] == "VIDEO_CLIP"

    # 1. 死镜头：连续 3 秒画面没有任何事件（换场景、字幕进出）。
    events = {0}
    for scene in scenes:
        events.add(round(scene["startFrame"] * 1000 / fps))
    for cue in cues:
        events.add(int(cue["startMs"]))
        events.add(int(cue["endMs"]))
    events.add(total_ms)
    ordered = sorted(events)
    flagged = set()
    for start, end in zip(ordered, ordered[1:]):
        if end - start <= MAX_STATIC_MS:
            continue
        scene = next((s for s in scenes
                      if s["startFrame"] * 1000 / fps <= start < s["endFrame"] * 1000 / fps), None)
        if scene is None or moving(scene) or scene["id"] in flagged:
            continue
        flagged.add(scene["id"])
        warnings.append(f"dead_stretch：场景 {scene['id']} 有 {(end - start) / 1000:.1f} 秒画面无变化，"
                        f"建议拆成多个镜头或加入视觉元素")

    # 2. 字幕读不完：中文按 9 字/秒 上限估算。
    for cue in cues:
        seconds = max(0.001, (cue["endMs"] - cue["startMs"]) / 1000)
        if len(cue["text"]) / seconds > CHARS_PER_SECOND:
            warnings.append(f"line_unread：字幕 {cue['id']} 每秒 {len(cue['text']) / seconds:.1f} 字，"
                            f"观众读不完，建议缩短文案或延长停留")

    # 3. 字号下限：短边的 2.6%。
    floor = min(project.width, project.height) * TEXT_FLOOR_RATIO
    size = document["video"].get("subtitleFontSize", 36)
    if size < floor:
        warnings.append(f"text_below_floor：字幕字号 {size}px 低于短边 {floor:.0f}px 下限，小屏会看不清")

    # 4. 首帧空镜：第 0 帧既没有字幕也没有图片/片段。
    first = scenes[0] if scenes else None
    if first is not None and not moving(first):
        covers = any(cue["startMs"] <= MIN_FIRST_FRAME_MS < cue["endMs"] for cue in cues)
        if not covers:
            warnings.append(f"first_frame_empty：第 0 帧只有背景，建议首帧就给标题或画面（场景 {first['id']}）")

    # 5. 长片无声：15 秒以上却没有任何配音、配乐或环境声。
    if total_ms >= SILENT_FILM_MS:
        voiced = any(scene.get("voice") for scene in scenes)
        sourced = any("clip" in scene and scene["clip"].get("audioMode") != "MUTE" for scene in scenes)
        has_audio = voiced or sourced or document.get("backgroundMusic") or document.get("ambience")
        if not has_audio:
            warnings.append("film_silent：全片没有配音或配乐，15 秒以上无声会明显失去节奏")

    return warnings[:12]
