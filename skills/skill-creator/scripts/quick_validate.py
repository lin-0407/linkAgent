#!/usr/bin/env python3
"""校验技能目录是否符合 Agent Skills 规范。

只依赖标准库：装了 PyYAML 就用它解析 frontmatter，没装走内置简易解析。

用法：
    quick_validate.py <skill_directory>
"""

import re
import sys
from pathlib import Path

ALLOWED_PROPERTIES = {
    "name",
    "description",
    "license",
    "compatibility",
    "metadata",
    "allowed-tools",
}
NAME_RE = re.compile(r"^[a-z0-9-]+$")
LINK_RE = re.compile(r"\]\(([^)]+)\)")
PATH_MENTION_RE = re.compile(r"`((?:scripts|references|assets)/[^`\s]+)`")
MAX_NAME_LEN = 64
MAX_DESCRIPTION_LEN = 1024
MAX_COMPATIBILITY_LEN = 500
MAX_BODY_LINES = 500


def parse_simple_yaml(text):
    """只解析顶层键值，够校验用；嵌套内容忽略。"""
    data = {}
    for raw in text.splitlines():
        if not raw.strip() or raw.lstrip().startswith("#"):
            continue
        if raw.startswith((" ", "\t")):
            continue
        match = re.match(r"^([A-Za-z0-9_-]+):\s*(.*)$", raw)
        if not match:
            continue
        key, value = match.group(1), match.group(2).strip()
        if value in ("", "|", ">", "|-", ">-"):
            data[key] = ""
            continue
        if len(value) >= 2 and value[0] == value[-1] and value[0] in "\"'":
            value = value[1:-1]
        data[key] = value
    return data


def parse_frontmatter(frontmatter_text):
    try:
        import yaml  # type: ignore
    except ImportError:
        return parse_simple_yaml(frontmatter_text), "simple"
    try:
        data = yaml.safe_load(frontmatter_text)
    except yaml.YAMLError as error:
        raise ValueError(f"frontmatter 不是合法 YAML：{error}") from error
    if data is None:
        return {}, "pyyaml"
    if not isinstance(data, dict):
        raise ValueError("frontmatter 必须是键值映射")
    return {str(k): v for k, v in data.items()}, "pyyaml"


def check_name(name, skill_path, errors):
    if not isinstance(name, str) or not name.strip():
        errors.append("缺少 name，或 name 不是非空字符串")
        return
    name = name.strip()
    if len(name) > MAX_NAME_LEN:
        errors.append(f"name 过长（{len(name)} 字符），上限 {MAX_NAME_LEN}")
    if not NAME_RE.match(name):
        errors.append(f"name '{name}' 只能用小写字母、数字和连字符")
        return
    if name.startswith("-") or name.endswith("-") or "--" in name:
        errors.append(f"name '{name}' 不能以连字符开头结尾，也不能含连续连字符")
    if name != skill_path.name:
        errors.append(f"name '{name}' 必须与目录名 '{skill_path.name}' 完全一致")


def check_description(description, errors, warnings):
    if not isinstance(description, str) or not description.strip():
        errors.append("缺少 description，或内容为空")
        return
    description = description.strip()
    if len(description) > MAX_DESCRIPTION_LEN:
        errors.append(f"description 过长（{len(description)} 字符），上限 {MAX_DESCRIPTION_LEN}")
    if "<" in description or ">" in description:
        warnings.append("description 含尖括号，部分实现会当标签解析")
    lowered = description.lower()
    if not any(k in lowered for k in ("use when", "when ", "当", "用于", "使用")):
        warnings.append("description 没写触发场景，建议补 Use when / 当… 之类的说明")


def collect_referenced_paths(body):
    paths = set()
    for match in LINK_RE.finditer(body):
        target = match.group(1).strip()
        if not target or target.startswith(("http://", "https://", "mailto:", "#")):
            continue
        paths.add(target.split("#")[0].strip())
    for match in PATH_MENTION_RE.finditer(body):
        paths.add(match.group(1).rstrip(".,;"))
    return {p for p in paths if p}


def validate_skill(skill_path):
    skill_path = Path(skill_path)
    errors, warnings = [], []

    skill_md = skill_path / "SKILL.md"
    if not skill_md.exists():
        return ["SKILL.md 不存在"], warnings

    content = skill_md.read_text(encoding="utf-8")
    if not content.startswith("---"):
        return ["缺少 YAML frontmatter（文件必须以 --- 开头）"], warnings

    match = re.match(r"^---\r?\n(.*?)\r?\n---\r?\n?(.*)$", content, re.DOTALL)
    if not match:
        return ["frontmatter 格式错误，找不到结束的 ---"], warnings

    frontmatter_text, body = match.group(1), match.group(2)

    try:
        frontmatter, parser = parse_frontmatter(frontmatter_text)
    except ValueError as error:
        return [str(error)], warnings
    if parser == "simple":
        warnings.append("未安装 PyYAML，使用内置简易解析，多行 description 可能判断不准")

    unexpected = set(frontmatter) - ALLOWED_PROPERTIES
    if unexpected:
        errors.append(
            "frontmatter 含未知字段："
            + ", ".join(sorted(unexpected))
            + "；允许的字段为："
            + ", ".join(sorted(ALLOWED_PROPERTIES))
        )

    check_name(frontmatter.get("name"), skill_path, errors)
    check_description(frontmatter.get("description"), errors, warnings)

    compatibility = frontmatter.get("compatibility")
    if isinstance(compatibility, str) and len(compatibility) > MAX_COMPATIBILITY_LEN:
        errors.append(f"compatibility 过长（{len(compatibility)} 字符），上限 {MAX_COMPATIBILITY_LEN}")

    body_lines = len(body.splitlines())
    if body_lines > MAX_BODY_LINES:
        warnings.append(f"正文 {body_lines} 行，超过建议的 {MAX_BODY_LINES} 行，考虑拆到 references/")

    missing = sorted(p for p in collect_referenced_paths(body) if not (skill_path / p).exists())
    if missing:
        warnings.append("正文引用了不存在的路径：" + ", ".join(missing))

    return errors, warnings


def main():
    if len(sys.argv) != 2:
        print("用法: quick_validate.py <skill_directory>")
        sys.exit(1)

    errors, warnings = validate_skill(sys.argv[1])
    for warning in warnings:
        print(f"提示: {warning}")
    for error in errors:
        print(f"错误: {error}")

    if errors:
        print(f"校验未通过，{len(errors)} 个错误")
        sys.exit(1)

    print("校验通过" + (f"，{len(warnings)} 条提示" if warnings else ""))


if __name__ == "__main__":
    main()
