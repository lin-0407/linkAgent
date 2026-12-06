"""固定编码、流式写帧和本地质量检查；清单是最后一步发布的成功凭据。"""

import hashlib
import json
import math
import os
import shutil
import signal
import subprocess
import threading
import time
import wave
from pathlib import Path

import numpy as np
from PIL import Image

from . import VERSION
from .contract import RenderError, contained, digest, load_project, require
from .visuals import Visuals
from .clips import ClipFrames, inspect_clips, original_audio
from .craft import review
from .quality import review_project as review_quality
from .music import Ambience, BackgroundMusic


class Control:
    def __init__(self, timeout):
        self.deadline = time.monotonic() + timeout
        self.cancelled = threading.Event()
        self.done = threading.Event()
        self.children = []
        self.lock = threading.Lock()
        self.log = None

    def check(self):
        if self.cancelled.is_set():
            raise RenderError("CANCELLED", "渲染已取消", 130)
        if time.monotonic() >= self.deadline:
            raise RenderError("TIMEOUT", "渲染超过本次时间限制", 124)

    def watch(self):
        while not self.done.wait(0.1):
            if self.cancelled.is_set() or time.monotonic() >= self.deadline:
                self.stop_children()
                return

    def stop_children(self):
        with self.lock:
            for child in self.children:
                if child.poll() is None:
                    child.kill()

    def spawn(self, args, stdin=None, stdout=None):
        self.check()
        # 只保留系统运行所需环境，不把部署者的数据库、OSS 或模型密钥传给编码器。
        environment = {key: value for key, value in os.environ.items()
                       if key in ("PATH", "SystemRoot", "WINDIR", "TEMP", "TMP", "LANG", "LD_LIBRARY_PATH")}
        child = subprocess.Popen(args, stdin=stdin, stdout=stdout, stderr=self.log, env=environment,
                                 start_new_session=os.name != "nt")
        with self.lock:
            self.children.append(child)
        if self.cancelled.is_set() or time.monotonic() >= self.deadline:
            self.stop_children()
            self.check()
        return child

    def run(self, args, capture=False, maximum=256 * 1024):
        child = self.spawn(args, stdout=subprocess.PIPE if capture else subprocess.DEVNULL)
        output = None
        if capture:
            # 原声解码和探测输出都设上限；不能把异常工具输出无限读入内存。
            chunks, size = [], 0
            try:
                while chunk := child.stdout.read(min(65536, maximum - size + 1)):
                    size += len(chunk)
                    require(size <= maximum, "媒体工具输出超过本次上限", "OUTPUT_TOO_LARGE")
                    chunks.append(chunk); self.check()
            finally:
                child.stdout.close()
            output = b"".join(chunks)
        child.wait()
        self.check()
        if child.returncode:
            raise RenderError("ENCODING_FAILED", "媒体工具执行失败，详见本次渲染日志", 4)
        return output


# 场景之间做 6 帧交叉淡化，硬切会让成片显得像幻灯片。
FADE_FRAMES = 6
# 按幕生成片段并缓存：改一幕只重编那一幕，其余直接复用既有 mp4。
# 关闭方式：RENDER_SEGMENT_CACHE=0（保留单趟编码路径，便于对照排查）。
SEGMENT_CACHE = os.environ.get("RENDER_SEGMENT_CACHE", "1") != "0"
SEGMENT_CACHE_MB = int(os.environ.get("RENDER_SEGMENT_CACHE_MB", "4096"))


def timestamp(milliseconds):
    hours, rest = divmod(milliseconds, 3600000)
    minutes, rest = divmod(rest, 60000)
    seconds, millis = divmod(rest, 1000)
    return f"{hours:02d}:{minutes:02d}:{seconds:02d},{millis:03d}"


def write_audio(project, output, control, clips, ffmpeg):
    peak, squares, samples_count = 0.0, 0.0, 0
    with wave.open(str(output), "wb") as destination, BackgroundMusic(project) as music, Ambience(project) as ambience:
        destination.setparams((2, 2, 48000, 0, "NONE", "not compressed"))
        for scene in project.document["scenes"]:
            control.check()
            # 每次只持有一个场景音轨，不把整片音频和原始视频帧一起缓存。
            start_sample = round(scene["startFrame"] * 48000 / project.fps)
            end_sample = round(scene["endFrame"] * 48000 / project.fps)
            mixed = np.zeros((end_sample - start_sample, 2), dtype=np.float32)
            if "clip" in scene and scene["clip"]["audioMode"] != "MUTE":
                mixed += original_audio(project, scene, clips[scene["clip"]["assetId"]], ffmpeg, control, len(mixed))
            voice = scene["voice"]
            if voice is not None:
                asset = project.assets[voice["assetId"]]
                with wave.open(str(asset), "rb") as source:
                    audio = np.frombuffer(source.readframes(source.getnframes()), dtype="<i2").reshape((-1, source.getnchannels())).astype(np.float32) / 32768
                    length = round(len(audio) * 48000 / source.getframerate())
                    source_axis = np.arange(len(audio), dtype=np.float64)
                    target_axis = np.arange(length, dtype=np.float64) * source.getframerate() / 48000
                    converted = np.column_stack([np.interp(target_axis, source_axis, audio[:, min(c, audio.shape[1] - 1)]) for c in range(2)]).astype(np.float32)
                offset = round(voice["offsetMs"] * 48)
                require(offset + len(converted) <= len(mixed), "旁白音轨量化后超出场景", "AUDIO_OVERFLOW")
                converted *= 10 ** (voice["gainDb"] / 20) * 0.85
                mixed[offset: offset + len(converted)] += converted
            mixed = music.mix(mixed, start_sample, control.check)
            # 环境声在主音轨与背景音乐之后叠加，不做压低，只保留独立音量与淡入淡出。
            mixed = ambience.mix(mixed, start_sample, control.check)
            current_peak = float(np.max(np.abs(mixed)))
            require(current_peak <= 0.95, "混合音轨超过编码峰值范围", "AUDIO_CLIPPING")
            peak = max(peak, current_peak)
            squares += float(np.sum(mixed.astype(np.float64) ** 2)); samples_count += mixed.size
            destination.writeframes((mixed * 32767).astype("<i2").tobytes())
    require(not project.expects_audio or peak > 0.0001, "音轨无有效声音", "AUDIO_SILENT")
    return {"sourcePeak": round(peak, 6), "sourceRms": round(math.sqrt(squares / samples_count), 6)}


def inspect_output(project, output, ffmpeg, ffprobe, control):
    raw = control.run([ffprobe, "-v", "error", "-count_frames", "-show_streams", "-show_format", "-of", "json", str(output)], True)
    require(len(raw) < 256 * 1024, "媒体探测响应过大", "QUALITY_FAILED")
    metadata = json.loads(raw)
    streams = metadata["streams"]
    videos = [s for s in streams if s["codec_type"] == "video"]
    audios = [s for s in streams if s["codec_type"] == "audio"]
    require(len(videos) == len(audios) == 1, "输出音视频流不正确", "QUALITY_FAILED")
    video, audio = videos[0], audios[0]
    control.log.write((json.dumps({"videoDuration": video.get("duration"), "audioDuration": audio.get("duration"),
                                  "containerDuration": metadata["format"].get("duration"),
                                  "frames": video.get("nb_read_frames")}) + "\n").encode("ascii"))
    control.log.flush()
    require(video["codec_name"] == "h264" and video["pix_fmt"] == "yuv420p"
            and video["width"] == project.width and video["height"] == project.height
            and int(video["nb_read_frames"]) == project.frame_count, "实际视频参数与工程不匹配", "QUALITY_FAILED")
    numerator, denominator = video["avg_frame_rate"].split("/")
    require(int(numerator) / int(denominator) == project.fps, "实际帧率不匹配", "QUALITY_FAILED")
    expected = project.frame_count / project.fps
    require(abs(float(video["duration"]) - expected) <= 1 / project.fps + .001
            and abs(float(metadata["format"]["duration"]) - expected) <= .065
            and abs(float(audio["duration"]) - expected) <= .065
            and audio["codec_name"] == "aac" and int(audio["sample_rate"]) == 48000 and audio["channels"] == 2,
            "实际音轨或封装时长超出容差", "QUALITY_FAILED")
    # 全片解码与实际编码音轨检查独立于渲染帧和输入旁白，不用文件存在代替媒体可用。
    control.run([ffmpeg, "-v", "error", "-xerror", "-threads", "2", "-protocol_whitelist", "file,pipe",
                 "-i", str(output), "-threads", "2", "-map", "0", "-f", "null", "-"])
    decoded = output.parent / "_decoded.wav"
    control.run([ffmpeg, "-v", "error", "-nostdin", "-threads", "2", "-protocol_whitelist", "file,pipe",
                 "-i", str(output), "-vn", "-threads", "2", "-c:a", "pcm_s16le", "-y", str(decoded)])
    peak, count, squares, clipped = 0, 0, 0.0, 0
    with wave.open(str(decoded), "rb") as source:
        while chunk := source.readframes(48000):
            values = np.frombuffer(chunk, dtype="<i2").astype(np.float64) / 32768
            peak = max(peak, float(np.max(np.abs(values))))
            squares += float(np.sum(values ** 2)); count += values.size
            clipped += int(np.count_nonzero(np.abs(values) >= 32767 / 32768))
    decoded.unlink()
    require((peak > .0001 if project.expects_audio else peak <= .0001) and clipped == 0,
            "编码音轨与声音方案不符或存在削波", "QUALITY_FAILED")
    for name, frame in (("start", 0), ("middle", project.frame_count // 2), ("end", project.frame_count - 1)):
        control.run([ffmpeg, "-v", "error", "-nostdin", "-threads", "2", "-protocol_whitelist", "file,pipe",
                     "-i", str(output), "-vf", f"select=eq(n\\,{frame})", "-threads", "2", "-frames:v", "1", "-y", str(output.parent / f"frame-{name}.png")])
    return {"videoCodec": "h264", "audioCodec": "aac", "width": project.width, "height": project.height,
            "fps": project.fps, "frameCount": project.frame_count, "videoDurationMs": round(float(video["duration"]) * 1000),
            "containerDurationMs": round(float(metadata["format"]["duration"]) * 1000), "audioSampleRate": 48000,
            "decodedPeak": round(peak, 6), "decodedRms": round(math.sqrt(squares / count), 6), "clippedSamples": clipped,
            "fullDecodePassed": True}


def digest_text(value):
    return hashlib.sha256(value.encode("utf-8")).hexdigest()


def _encoder(path, project, ffmpeg, control):
    """单幕片段编码器：只写画面，音轨在最后一步统一混入。"""
    command = [ffmpeg, "-v", "error", "-nostdin", "-threads", "2", "-filter_threads", "1",
               "-f", "rawvideo", "-pix_fmt", "rgb24", "-s:v", f"{project.width}x{project.height}",
               "-r", str(project.fps), "-i", "pipe:0",
               "-c:v", "libx264", "-preset", "veryfast", "-crf", "22", "-threads", "2",
               "-pix_fmt", "yuv420p", "-movflags", "+faststart", "-y", str(path)]
    return control.spawn(command, stdin=subprocess.PIPE, stdout=subprocess.DEVNULL)


def _write_scene(project, visuals, scene, decoder, previous, control, sink, guard=None):
    """把一幕的帧写进 sink；返回最后一帧，供下一幕的入场过渡使用。"""
    first, last = scene["startFrame"], scene["endFrame"] - 1
    try:
        for frame in range(first, scene["endFrame"]):
            control.check()
            if guard:
                guard(frame)
            source = decoder.frame() if decoder else None
            try:
                image = visuals.frame(scene, frame, True, source)
                if previous is not None and frame - first < FADE_FRAMES:
                    mixed = Image.blend(previous, image, (frame - first + 1) / FADE_FRAMES)
                    image.close(); image = mixed
                try:
                    sink(image.tobytes())
                finally:
                    if frame == last and previous is not image:
                        if previous is not None:
                            previous.close()
                        previous = image.copy()
                    image.close()
            finally:
                if source is not None:
                    source.close()
        if decoder:
            decoder.finish()
    finally:
        if decoder:
            decoder.close()
    return previous


def _segment_key(project, font_sha, scene, previous_key):
    """
    片段缓存键：画面输入、画幅帧率、字体、字幕样式，加上前一幕的键。

    前一幕参与键是因为相邻场景之间有 6 帧交叉淡化；上一幕变了，这一幕头几帧也会变。
    场景自带绝对起止帧，所以时间线一变，后续片段自动失效——宁可重编，也不能错位。
    """
    payload = {"version": VERSION, "font": font_sha, "width": project.width, "height": project.height,
               "fps": project.fps, "video": project.document.get("video"), "scene": scene,
               "previous": previous_key}
    return digest_text(json.dumps(payload, ensure_ascii=False, sort_keys=True))


def _last_frame(path, ffmpeg, control, scratch):
    """从已缓存的片段里取最后一帧，保证入场过渡与「上一幕刚渲染完」一致。"""
    target = scratch / (path.stem + ".last.png")
    try:
        control.run([ffmpeg, "-v", "error", "-nostdin", "-sseof", "-0.2", "-i", str(path),
                     "-frames:v", "1", "-y", str(target)], True)
        if target.is_file():
            return Image.open(target).convert("RGB")
    except Exception:
        return None
    return None


def _encode_segments(project, visuals, clips, output, font_path, ffmpeg, control, cache=None):
    """逐幕编码到缓存片段，再无损拼接并混入音轨；返回复用了几段。"""
    root = _cache_root(project, cache)
    root.mkdir(parents=True, exist_ok=True)
    font_sha = digest(Path(font_path))
    scenes = project.document["scenes"]
    segments, reused, previous_key, previous = [], 0, "none", None
    # 封面不带字幕，只能单独画：从片段里截会把字幕一起截进封面。
    cover_scene = scenes[0]
    cover_decoder = (ClipFrames(project, cover_scene, clips[cover_scene["clip"]["assetId"]], ffmpeg, control)
                     if "clip" in cover_scene else None)
    try:
        source = cover_decoder.frame() if cover_decoder else None
        try:
            cover = visuals.frame(cover_scene, 0, False, source)
            cover.save(output / "cover.png"); cover.close()
        finally:
            if source is not None:
                source.close()
    finally:
        if cover_decoder:
            cover_decoder.close()
    try:
        for scene in scenes:
            key = _segment_key(project, font_sha, scene, previous_key)
            cached = root / f"{key}.mp4"
            if cached.is_file() and cached.stat().st_size > 8192:
                if previous is not None:
                    previous.close()
                previous = _last_frame(cached, ffmpeg, control, root)
                segments.append(cached); reused += 1; previous_key = key
                continue
            partial = root / f".{key}.part.mp4"
            decoder = (ClipFrames(project, scene, clips[scene["clip"]["assetId"]], ffmpeg, control)
                       if "clip" in scene else None)
            child = _encoder(partial, project, ffmpeg, control)
            try:
                def guard(frame):
                    if frame % 24 == 0:
                        require((output / "render.log").stat().st_size <= 1024**2,
                                "渲染日志超过本次大小限制", "OUTPUT_TOO_LARGE")
                previous = _write_scene(project, visuals, scene, decoder, previous, control,
                                        child.stdin.write, guard)
                child.stdin.close(); child.wait()
            except BrokenPipeError as error:
                control.check()
                raise RenderError("ENCODING_FAILED", "片段编码器提前结束，详见渲染日志", 4) from error
            control.check()
            if child.returncode:
                raise RenderError("ENCODING_FAILED", "片段编码失败，详见渲染日志", 4)
            partial.replace(cached)
            segments.append(cached); previous_key = key
    finally:
        if previous is not None:
            previous.close()
    listing = output / "_segments.txt"
    listing.write_text("".join(f"file '{item.as_posix()}'\n" for item in segments), encoding="utf-8")
    merged = output / "_video.only.mp4"
    control.run([ffmpeg, "-v", "error", "-nostdin", "-f", "concat", "-safe", "0", "-i", str(listing),
                 "-c", "copy", "-y", str(merged)], False)
    require(merged.is_file() and merged.stat().st_size > 0, "拼接片段失败", "ENCODING_FAILED")
    control.run([ffmpeg, "-v", "error", "-nostdin", "-i", str(merged), "-i", str(output / "_audio.wav"),
                 "-map", "0:v:0", "-map", "1:a:0", "-c:v", "copy", "-c:a", "aac", "-b:a", "160k",
                 "-ar", "48000", "-ac", "2", "-movflags", "+faststart", "-y",
                 str(output / "_video.partial.mp4")], False)
    merged.unlink(missing_ok=True); listing.unlink(missing_ok=True)
    _trim_cache(root, SEGMENT_CACHE_MB * 1024 * 1024)
    return reused


def _trim_cache(root, limit_bytes):
    """缓存只保留最近用到的片段；超出上限从最旧的开始删。"""
    try:
        files = [item for item in root.glob("*.mp4") if item.is_file()]
        total = sum(item.stat().st_size for item in files)
        if total <= limit_bytes:
            return
        for item in sorted(files, key=lambda entry: entry.stat().st_mtime):
            if total <= limit_bytes:
                break
            size = item.stat().st_size
            item.unlink(missing_ok=True)
            total -= size
    except OSError:
        pass


def _cache_root(project, configured=None):
    """缓存放在 run 目录之外：每次尝试都是新目录，放在里面就永远命中不了。"""
    if configured:
        return Path(configured)
    override = os.environ.get("RENDER_SEGMENT_CACHE_DIR")
    if override:
        return Path(override)
    try:
        run_dir = project.root.parent
        return run_dir.parent / "_segments"
    except Exception:
        return project.root / "_segments"


def render(input_path, work_root, output_dir, font_path, ffmpeg="ffmpeg", ffprobe="ffprobe", timeout=600,
           segment_cache=None):
    control = Control(timeout)
    started = time.monotonic()
    project = load_project(Path(input_path), Path(work_root))
    output = contained(Path(output_dir), project.root)
    require(output != project.root and not output.exists(), "输出目录必须是本次尝试的新目录", "OUTPUT_EXISTS")
    for binary in (ffmpeg, ffprobe):
        if shutil.which(binary) is None:
            raise RenderError("ENVIRONMENT_MISSING", "缺少 FFmpeg 或 FFprobe", 3)
    visuals = Visuals(project, font_path)
    # 在启动编码前检查每个场景的实际文字布局，溢出不能拖到半片后才发现。
    try:
        for scene in project.document["scenes"]:
            preview = visuals.frame(scene, scene["startFrame"], False); preview.close()
    except Exception:
        visuals.close()
        raise
    require(shutil.disk_usage(project.root).free >= 600 * 1024**2, "工作目录可用空间不足", "DISK_SPACE_LOW")
    output.mkdir(parents=True, exist_ok=False)
    old_handlers = {}
    for sig in (signal.SIGINT, signal.SIGTERM):
        if threading.current_thread() is threading.main_thread():
            old_handlers[sig] = signal.signal(sig, lambda *_: control.cancelled.set())
    watchdog = threading.Thread(target=control.watch, name="renderer-deadline", daemon=True)
    watchdog.start()
    intermediates = ("_audio.wav", "_video.partial.mp4", "_decoded.wav", "_manifest.partial.json")
    previous = None
    try:
        with (output / "render.log").open("wb") as log:
            control.log = log
            log.write(f"renderer={VERSION} inputHash={project.document['inputHash']} frames={project.frame_count}\n".encode("ascii"))
            log.flush()
            clips = inspect_clips(project, ffprobe, control)
            levels = write_audio(project, output / "_audio.wav", control, clips, ffmpeg)
            cues = project.document["subtitles"]
            srt = "\n\n".join(f"{index}\n{timestamp(cue['startMs'])} --> {timestamp(cue['endMs'])}\n{cue['text']}"
                                for index, cue in enumerate(cues, 1)) + "\n"
            (output / "subtitles.srt").write_text(srt, encoding="utf-8")
            if SEGMENT_CACHE:
                reused = _encode_segments(project, visuals, clips, output, font_path, ffmpeg, control,
                                          segment_cache)
                # 片段路径在内部管理过渡帧，外层不再持有上一帧。
                previous = None
            else:
                command = [ffmpeg, "-v", "error", "-nostdin", "-threads", "2", "-filter_threads", "1",
                           "-f", "rawvideo", "-pix_fmt", "rgb24", "-s:v", f"{project.width}x{project.height}",
                           "-r", str(project.fps), "-i", "pipe:0", "-protocol_whitelist", "file,pipe",
                           "-i", str(output / "_audio.wav"), "-map", "0:v:0", "-map", "1:a:0",
                           "-c:v", "libx264", "-preset", "veryfast", "-crf", "22", "-threads", "2",
                           "-pix_fmt", "yuv420p", "-c:a", "aac",
                           "-b:a", "160k", "-ar", "48000", "-ac", "2", "-movflags", "+faststart", "-y",
                           str(output / "_video.partial.mp4")]
                child = control.spawn(command, stdin=subprocess.PIPE, stdout=subprocess.DEVNULL)
                try:
                    for scene in project.document["scenes"]:
                        decoder = (ClipFrames(project, scene, clips[scene["clip"]["assetId"]], ffmpeg, control)
                                   if "clip" in scene else None)
                        first = scene["startFrame"]
                        last = scene["endFrame"] - 1
                        try:
                            for frame in range(first, scene["endFrame"]):
                                control.check()
                                if frame % 24 == 0:
                                    require((output / "render.log").stat().st_size <= 1024**2
                                            and (not (output / "_video.partial.mp4").exists()
                                                 or (output / "_video.partial.mp4").stat().st_size <= 512 * 1024**2),
                                            "输出或日志超过本次大小限制", "OUTPUT_TOO_LARGE")
                                source = decoder.frame() if decoder else None
                                try:
                                    if frame == 0:
                                        cover = visuals.frame(scene, frame, False, source)
                                        cover.save(output / "cover.png"); cover.close()
                                    image = visuals.frame(scene, frame, True, source)
                                    if previous is not None and frame - first < FADE_FRAMES:
                                        mixed = Image.blend(previous, image, (frame - first + 1) / FADE_FRAMES)
                                        image.close(); image = mixed
                                    try:
                                        child.stdin.write(image.tobytes())
                                    finally:
                                        if frame == last and previous is not image:
                                            if previous is not None:
                                                previous.close()
                                            previous = image.copy()
                                        image.close()
                                finally:
                                    if source is not None:
                                        source.close()
                            if decoder:
                                decoder.finish()
                        finally:
                            if decoder:
                                decoder.close()
                    child.stdin.close()
                    child.wait()
                except BrokenPipeError as error:
                    control.check()
                    raise RenderError("ENCODING_FAILED", "编码器提前结束，详见渲染日志", 4) from error
                control.check()
                if child.returncode:
                    raise RenderError("ENCODING_FAILED", "视频编码失败，详见渲染日志", 4)
                reused = 0
            media_quality = inspect_output(project, output / "_video.partial.mp4", ffmpeg, ffprobe, control)
        for asset in project.document["assets"]:
            require(digest(project.assets[asset["id"]]) == asset["sha256"], "渲染期间源资产发生变化", "ASSET_CHANGED")
        (output / "_video.partial.mp4").rename(output / "video.mp4")
        files = {}
        for name in ("video.mp4", "subtitles.srt", "cover.png", "frame-start.png", "frame-middle.png", "frame-end.png", "render.log"):
            file = output / name
            files[name] = {"name": name, "bytes": file.stat().st_size, "sha256": digest(file)}
        # 质量门在渲染现场跑一次，结果进产物清单：判定与成片同一份输入，不会口径漂移。
        try:
            quality = review_quality(project, output / "video.mp4", ffmpeg)
        except Exception as error:  # 评审本身失败不能让一条已经渲染好的片子作废
            quality = {"passed": False, "skipped": True,
                       "issues": [{"code": "quality_unavailable", "severity": "warn",
                                   "message": f"成片质量检查未能完成：{error}"}]}
        result = {"schemaVersion": 1, "rendererVersion": VERSION, "runId": project.document["runId"],
                  "attemptId": project.document["attemptId"], "storyboardId": project.document["storyboardId"],
                  "inputHash": project.document["inputHash"], "fontSha256": digest(Path(font_path)),
                  "durationMs": round(project.duration_ms), "elapsedMs": round((time.monotonic() - started) * 1000),
                  "media": media_quality | levels, "files": files, "quality": quality,
                  "segments": {"total": len(project.document["scenes"]), "reused": reused},
                  "warnings": review(project) + ["字幕文意由输入提供；本地检查不等同于 ASR 对齐或发布前完整试映"]}
        if project.document["schemaVersion"] == 2:
            result["inputSchemaVersion"] = 2
            result["clipSources"] = clips
        control.check()
        partial = output / "_manifest.partial.json"
        partial.write_text(json.dumps(result, ensure_ascii=False, indent=2), encoding="utf-8")
        partial.rename(output / "manifest.json")
        return result
    finally:
        if previous is not None:
            previous.close()
        control.done.set(); control.stop_children(); watchdog.join(timeout=2)
        for child in control.children:
            try:
                child.wait(timeout=2)
            except subprocess.TimeoutExpired:
                child.kill(); child.wait()
        for name in intermediates:
            (output / name).unlink(missing_ok=True)
        visuals.close()
        for sig, handler in old_handlers.items():
            signal.signal(sig, handler)
