#!/usr/bin/env python3
"""新建技能骨架：只生成 SKILL.md 和空目录，不放占位文件。

用法：
    init_skill.py <skill-name> --path <output-directory> [--with-dirs scripts,references,assets]

例：
    init_skill.py api-conventions --path skills
"""

import re
import sys
from pathlib import Path

NAME_RE = re.compile(r"^[a-z0-9]+(-[a-z0-9]+)*$")
MAX_NAME_LEN = 64
DEFAULT_DIRS = ("scripts", "references", "assets")

SKILL_TEMPLATE = """---
name: {skill_name}
description: TODO 一句话说明这个技能做什么，再加上触发场景（Use when ...）。
---

# {skill_title}

## 什么时候用

TODO 写具体请求场景，用户会怎么问、要产出什么。

## 怎么做

TODO 写步骤。能用命令就用命令，能引用脚本就引用脚本。

## 边界

TODO 写清楚不该用它做什么，以及容易出错的判断点。
"""


def title_case(skill_name):
    return " ".join(word.capitalize() for word in skill_name.split("-"))


def init_skill(skill_name, path, dirs):
    if len(skill_name) > MAX_NAME_LEN:
        print(f"错误: 技能名过长（{len(skill_name)} 字符），上限 {MAX_NAME_LEN}")
        return None
    if not NAME_RE.match(skill_name):
        print("错误: 技能名只能用小写字母、数字和单个连字符分隔，例如 api-conventions")
        return None

    skill_dir = Path(path).resolve() / skill_name
    if skill_dir.exists():
        print(f"错误: 目录已存在 {skill_dir}")
        return None

    try:
        skill_dir.mkdir(parents=True)
        (skill_dir / "SKILL.md").write_text(
            SKILL_TEMPLATE.format(skill_name=skill_name, skill_title=title_case(skill_name)),
            encoding="utf-8",
        )
    except OSError as error:
        print(f"错误: 创建失败 {error}")
        return None

    created = []
    for name in dirs:
        (skill_dir / name).mkdir(exist_ok=True)
        created.append(name)

    print(f"已创建 {skill_dir}")
    print("  SKILL.md" + ("".join(f"\n  {name}/" for name in created)))
    print("\n下一步:")
    print("1. 先写 scripts/references/assets 里的内容，再回填 SKILL.md")
    print("2. 补 frontmatter 的 description，写清做什么和什么时候用")
    print(f"3. 校验: python skills/skill-creator/scripts/quick_validate.py skills/{skill_name}")
    return skill_dir


def main():
    args = [a for a in sys.argv[1:]]
    if not args or args[0] in ("-h", "--help"):
        print("用法: init_skill.py <skill-name> --path <output-directory> [--with-dirs scripts,references,assets]")
        sys.exit(1)

    skill_name = args[0]
    path = "skills"
    dirs = ()
    index = 1
    while index < len(args):
        if args[index] == "--path" and index + 1 < len(args):
            path = args[index + 1]
            index += 2
        elif args[index] == "--with-dirs" and index + 1 < len(args):
            dirs = tuple(d.strip().rstrip("/") for d in args[index + 1].split(",") if d.strip())
            index += 2
        else:
            print(f"未知参数: {args[index]}")
            sys.exit(1)

    unknown = [d for d in dirs if d not in DEFAULT_DIRS]
    if unknown:
        print(f"错误: 目录名只能是 {', '.join(DEFAULT_DIRS)}，收到 {', '.join(unknown)}")
        sys.exit(1)

    sys.exit(0 if init_skill(skill_name, path, dirs) else 1)


if __name__ == "__main__":
    main()
