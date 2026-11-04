"""固定图文构图与逐帧动画，文字在编码前按真实字形度量。"""

import math
from pathlib import Path

from fontTools.ttLib import TTFont
from PIL import Image, ImageDraw, ImageFilter, ImageFont, ImageOps

from .contract import RenderError, cjk_sc_font_index, require


class Visuals:
    def __init__(self, project, font_path):
        self.project = project
        self.scale = project.width / 1280
        self.font_path = Path(font_path)
        if not self.font_path.is_file():
            raise RenderError("FONT_MISSING", "需要部署可用的中文字体", 3)
        try:
            # TTC 的 face 0 是日文字形；简体中文成片必须显式选中 SC face。
            self.font_index = cjk_sc_font_index(self.font_path)
            with TTFont(str(self.font_path), fontNumber=self.font_index, lazy=True) as font:
                coverage = font.getBestCmap()
            subtitle_size = project.document["video"].get("subtitleFontSize", 36)
            self.subtitle_line_height = round(subtitle_size * 49 / 36)
            # display 只在无正文的标题场景启用，字重与正文拉开层次。
            self.fonts = {name: ImageFont.truetype(str(self.font_path), round(size * self.scale),
                                                   index=self.font_index)
                          for name, size in (("display", 64), ("title", 48), ("body", 30),
                                             ("subtitle", subtitle_size), ("label", 20))}
        except Exception as error:
            raise RenderError("FONT_INVALID", "中文字体无法加载", 3) from error
        visible_scenes = [s for s in project.document["scenes"] if s["layout"] != "VIDEO_CLIP"]
        # 片段标题只作元数据，不应因未绘制的文字而拒绝实际视频；字幕仍单独检查。
        texts = [s["title"] for s in visible_scenes]
        texts += [t for s in visible_scenes for t in s["body"]]
        texts += [c["text"] for c in project.document["subtitles"]]
        missing = {ord(c) for value in texts for c in value if not c.isspace() and ord(c) not in coverage}
        if missing:
            raise RenderError("FONT_GLYPH_MISSING", "字体缺少工程所需字形", 3)
        self.layouts = {}
        for scene in visible_scenes:
            if scene["layout"] == "COMPARE_CARD":
                require(len(scene["body"]) == 2, "对比构图需要两个对比项")
            title = self.wrap(scene["title"], "title", 1120, 2)
            body_width = 500 if scene["layout"] in ("SPLIT_CARD", "COMPARE_CARD") else 1080
            body = [self.wrap(item, "body", body_width, 3) for item in scene["body"]]
            require(sum(len(rows) for rows in body) <= (6 if scene["layout"] == "COMPARE_CARD" else 5), "正文无法放入安全区域", "TEXT_OVERFLOW")
            self.layouts[scene["id"]] = (title, body)
        self.cues = {cue["id"]: self.wrap(cue["text"], "subtitle", 1100, 2)
                     for cue in project.document["subtitles"]}
        # 字幕底板按实际字宽自适应，比整幅黑条更轻。
        measure = ImageDraw.Draw(Image.new("RGB", (1, 1)))
        self.cue_widths = {cue: max(measure.textlength(row, font=self.fonts["subtitle"]) for row in rows)
                           for cue, rows in self.cues.items()}
        self.order = {scene["id"]: index for index, scene in enumerate(project.document["scenes"], 1)}
        # 无正文的标题场景改用大字居中构图：原版 48px 贴顶，画面中段整片空白。
        self.hero = {}
        for scene in visible_scenes:
            if scene["layout"] != "TITLE_CARD" or scene["body"]:
                continue
            for kind, width in (("display", 1040), ("title", 1120)):
                try:
                    rows = self.wrap(scene["title"], kind, width, 2)
                except RenderError:
                    continue
                self.hero[scene["id"]] = (kind, rows, 86 if kind == "display" else 64)
                break
        self.loaded_id, self.loaded_image = None, None
        self.backdrops, self.bleeds = {}, {}

    def wrap(self, text, kind, width, limit):
        measure = ImageDraw.Draw(Image.new("RGB", (1, 1)))
        rows, current = [], ""
        for character in text:
            if character == "\n":
                rows.append(current); current = ""
                continue
            if measure.textlength(current + character, font=self.fonts[kind]) > (width - 8) * self.scale:
                rows.append(current); current = character
            else:
                current += character
        if current:
            rows.append(current)
        require(rows and len(rows) <= limit, "文字超过布局安全范围，请缩短内容", "TEXT_OVERFLOW")
        return rows

    def box(self, draw, coords, color, radius=16):
        draw.rounded_rectangle(tuple(round(v * self.scale) for v in coords), radius=round(radius * self.scale), fill=color)

    def lines(self, draw, rows, kind, x, y, color="#f4f7fb", center=False):
        height = {"title": 64, "body": 44, "subtitle": self.subtitle_line_height, "label": 30}[kind]
        for row in rows:
            px = x * self.scale
            if center:
                px -= draw.textlength(row, font=self.fonts[kind]) / 2
            draw.text((round(px), round(y * self.scale)), row, font=self.fonts[kind], fill=color, anchor="lt")
            y += height
        return y

    # ---------------------------------------------------------------- 背景与装饰

    @staticmethod
    def _rgb(value):
        return tuple(int(value[index:index + 2], 16) for index in (1, 3, 5))

    @staticmethod
    def _mix(first, second, ratio):
        return tuple(round(a + (b - a) * ratio) for a, b in zip(first, second))

    @staticmethod
    def _luminance(color):
        linear = [c / 255 / 12.92 if c / 255 <= .04045 else (((c / 255) + .055) / 1.055) ** 2.4 for c in color]
        return sum(c * w for c, w in zip(linear, (.2126, .7152, .0722)))

    def backdrop(self, scene):
        """竖直渐变加一层极淡光斑：大色块不再是死板纯色，且不改变背景亮度约束。"""
        cached = self.backdrops.get(scene["id"])
        if cached is not None:
            return cached
        base = self._rgb(scene["background"])
        top = self._mix(base, (255, 255, 255), .09)
        if self._luminance(top) > .17:
            top = base
        bottom = self._mix(base, (0, 0, 0), .38)
        width, height = self.project.width, self.project.height
        image = Image.new("RGB", (width, height), bottom)
        draw = ImageDraw.Draw(image)
        for y in range(height):
            draw.line(((0, y), (width, y)), fill=self._mix(top, bottom, y / max(1, height - 1)))
        seed = int(self.project.document["seed"])
        glow = Image.new("L", (width, height), 0)
        radius = width * .58
        center_x = width * (.16 + (seed % 7) / 22)
        center_y = height * (.10 + (seed % 5) / 40)
        ImageDraw.Draw(glow).ellipse((center_x - radius, center_y - radius,
                                      center_x + radius, center_y + radius), fill=44)
        glow = glow.filter(ImageFilter.GaussianBlur(radius * .42))
        image.paste(Image.new("RGB", (width, height), self._mix(base, (255, 255, 255), .45)), (0, 0), glow)
        glow.close()
        self.backdrops[scene["id"]] = image
        return image

    def bleed(self, scene):
        """全屏图先铺一层放大模糊的同图，避免图片之外剩下大片纯色。"""
        cached = self.bleeds.get(scene["id"])
        if cached is not None:
            return cached
        width, height = self.project.width, self.project.height
        filled = ImageOps.fit(self.loaded_image, (width, height), centering=(.5, .5))
        filled = filled.filter(ImageFilter.GaussianBlur(round(26 * self.scale)))
        filled = Image.blend(filled, Image.new("RGB", (width, height), (6, 10, 18)), .55)
        self.bleeds[scene["id"]] = filled
        return filled

    def chrome(self, draw, scene, frame_no):
        """右下角场景序号与底部进度线，给整片一个稳定的观看坐标。"""
        total = len(self.order)
        index = self.order.get(scene["id"])
        if index is not None:
            draw.text((round(1200 * self.scale), round(96 * self.scale)), f"{index:02d} / {total:02d}",
                      font=self.fonts["label"], fill="#8fa3b8", anchor="rt")
        width, height = self.project.width, self.project.height
        bar = max(2, round(3 * self.scale))
        ratio = min(1.0, (frame_no + 1) / max(1, self.project.frame_count))
        draw.rectangle((0, height - bar, width, height), fill="#1b2735")
        draw.rectangle((0, height - bar, round(width * ratio), height), fill="#f0c56d")

    def intro(self, image, rows, frame_no, scene, top=92):
        """标题前若干帧淡入上浮；只影响视觉，不改旁白与字幕时间轴。"""
        span = min(12, max(1, scene["endFrame"] - scene["startFrame"]))
        progress = min(1.0, (frame_no - scene["startFrame"] + 1) / span)
        eased = 1 - (1 - progress) ** 3
        if eased >= 1:
            self.lines(ImageDraw.Draw(image), rows, "title", 80, top)
            return
        overlay = Image.new("RGBA", image.size, (0, 0, 0, 0))
        draw = ImageDraw.Draw(overlay)
        fill = (244, 247, 251, round(255 * eased))
        y = top + (1 - eased) * 16
        for row in rows:
            draw.text((round(80 * self.scale), round(y * self.scale)), row,
                      font=self.fonts["title"], fill=fill, anchor="lt")
            y += 64
        image.paste(overlay, (0, 0), overlay)
        overlay.close()

    def hero_frame(self, image, scene, frame_no):
        """无正文标题场景：大字号标题加一条强调短横，整体在安全区内垂直居中。"""
        kind, rows, line = self.hero[scene["id"]]
        block = line * len(rows) + 58
        top = min(470, max(150, round(322 - block / 2)))
        span = min(14, max(1, scene["endFrame"] - scene["startFrame"]))
        progress = min(1.0, (frame_no - scene["startFrame"] + 1) / span)
        eased = 1 - (1 - progress) ** 3
        overlay = Image.new("RGBA", image.size, (0, 0, 0, 0))
        draw = ImageDraw.Draw(overlay)
        y = top + (1 - eased) * 16
        for row in rows:
            draw.text((round(80 * self.scale), round(y * self.scale)), row,
                      font=self.fonts[kind], fill=(244, 247, 251, round(255 * eased)), anchor="lt")
            y += line
        rule_top = y + 26
        draw.rounded_rectangle((round(80 * self.scale), round(rule_top * self.scale),
                                round(176 * self.scale), round((rule_top + 5) * self.scale)),
                               radius=round(3 * self.scale), fill=(240, 197, 109, round(255 * eased)))
        image.paste(overlay, (0, 0), overlay)
        overlay.close()

    def bullets(self, image, draw, scene, body, frame_no, top=246):
        """文字页正文：编号 + 细分隔线，逐条淡入；整宽灰块会让每页都像同一张幻灯片。"""
        overlay = Image.new("RGBA", image.size, (0, 0, 0, 0))
        pen = ImageDraw.Draw(overlay)
        y = top
        for index, rows in enumerate(body):
            appear = scene["startFrame"] + 4 + index * 6
            progress = min(1.0, max(0.0, (frame_no - appear + 1) / 8))
            if progress > 0:
                eased = 1 - (1 - progress) ** 3
                alpha = round(255 * eased)
                pen.text((round(80 * self.scale), round((y + 2) * self.scale)), f"{index + 1:02d}",
                         font=self.fonts["label"], fill=(240, 197, 109, alpha), anchor="lt")
                pen.rectangle((round(80 * self.scale), round((y - 14) * self.scale),
                               round(1200 * self.scale), round((y - 13) * self.scale)),
                              fill=(255, 255, 255, round(alpha * .10)))
                for row in rows:
                    pen.text((round(142 * self.scale), round(y * self.scale)), row,
                             font=self.fonts["body"], fill=(226, 233, 242, alpha), anchor="lt")
                    y += 44
            else:
                y += 44 * len(rows)
            y += 30
        require(y <= 582, "正文会遮挡字幕安全区", "TEXT_OVERFLOW")
        image.paste(overlay, (0, 0), overlay)
        overlay.close()

    def load(self, asset_id):
        if self.loaded_id != asset_id:
            if self.loaded_image is not None:
                self.loaded_image.close()
            with Image.open(self.project.assets[asset_id]) as source:
                self.loaded_image = source.convert("RGB")
            self.loaded_id = asset_id

    def frame(self, scene, frame_no, subtitles=True, clip_frame=None):
        if scene["layout"] == "VIDEO_CLIP":
            # 视频保留实际画面，不套用图文标题模板；元数据标题不覆盖录屏内容。
            image = clip_frame.copy() if clip_frame is not None else Image.new("RGB", (self.project.width, self.project.height))
            draw = ImageDraw.Draw(image)
            if subtitles:
                self.subtitle(draw, frame_no)
            self.chrome(draw, scene, frame_no)
            return image
        image = self.backdrop(scene).copy()
        draw = ImageDraw.Draw(image)
        layout = scene["layout"]
        if layout in ("IMAGE_CARD", "SPLIT_CARD"):
            self.load(scene["imageAssetId"])
        if layout == "IMAGE_CARD":
            image.paste(self.bleed(scene), (0, 0))
        local = (frame_no - scene["startFrame"]) / max(1, scene["endFrame"] - scene["startFrame"] - 1)
        # 固定缓动只移动视觉资产，不变更旁白和字幕的时间轴。
        movement = (1 - math.cos(local * math.pi)) / 2
        self.box(draw, (62, 32, 70 + 175 * movement, 39), "#f0c56d", 3)
        title, body = self.layouts[scene["id"]]
        bullets_top = None
        if scene["id"] in self.hero:
            self.hero_frame(image, scene, frame_no)
        elif layout == "TITLE_CARD" and body:
            # 标题加编号列表作为一个整体垂直居中，避免内容全挤在顶部三分之一。
            block = 64 * len(title) + 46 + sum(44 * len(rows) + 30 for rows in body)
            bullets_top = min(440, max(110, round(300 - block / 2)))
            self.intro(image, title, frame_no, scene, bullets_top)
            bullets_top += 64 * len(title) + 46
        else:
            self.intro(image, title, frame_no, scene)
        if layout in ("IMAGE_CARD", "SPLIT_CARD"):
            bounds = (80, 248, 1200, 546) if layout == "IMAGE_CARD" else (700, 248, 1200, 550)
            x1, y1, x2, y2 = (round(v * self.scale) for v in bounds)
            fitted = ImageOps.fit(self.loaded_image, (x2-x1, y2-y1), centering=(0.45 + movement * 0.1, 0.5))
            image.paste(fitted, (x1, y1)); fitted.close()
            if layout == "IMAGE_CARD":
                require(not body, "全屏图布局的正文应放在图片或其他场景，避免遮挡")
        if layout == "COMPARE_CARD":
            for index, rows in enumerate(body):
                self.box(draw, (80 + index * 570, 265, 630 + index * 570, 540), "#182536")
                self.lines(draw, rows, "body", 106 + index * 570, 300)
        elif layout == "TITLE_CARD" and body:
            self.bullets(image, draw, scene, body, frame_no, bullets_top)
        elif layout != "IMAGE_CARD":
            cursor = 270
            for index, rows in enumerate(body):
                self.box(draw, (80, cursor - 10, (640 if layout == "SPLIT_CARD" else 1200),
                                cursor + 44 * len(rows) + 8), "#182536")
                cursor = self.lines(draw, rows, "body", 102, cursor) + 24
            require(cursor <= 574, "正文会遮挡字幕安全区", "TEXT_OVERFLOW")
        if subtitles:
            self.subtitle(draw, frame_no)
        self.chrome(draw, scene, frame_no)
        return image

    def subtitle(self, draw, frame_no):
        timestamp = frame_no * 1000 / self.project.fps
        for cue in self.project.document["subtitles"]:
            if cue["startMs"] <= timestamp < cue["endMs"]:
                rows = self.cues[cue["id"]]
                # 字号变大时向上扩展安全区，保持底部位置，旧工程仍采用原字号和原坐标。
                top = (618 if len(rows) == 1 else 572) - (self.subtitle_line_height - 49) * len(rows)
                half = self.cue_widths[cue["id"]] / 2 / self.scale + 30
                self.box(draw, (640 - half, top - 12, 640 + half, top + self.subtitle_line_height * len(rows) + 10),
                         "#08101c", 10)
                self.lines(draw, rows, "subtitle", 640, top, center=True)
                break

    def close(self):
        for image in (self.loaded_image, *self.backdrops.values(), *self.bleeds.values()):
            if image is not None:
                image.close()
        self.backdrops.clear()
        self.bleeds.clear()
        self.loaded_image = None
