#!/usr/bin/env python3
"""把技能目录打包成可分发的 .skill 文件（zip）。

用法：
    package_skill.py <path/to/skill-folder> [output-directory]

例：
    package_skill.py skills/api-conventions
    package_skill.py skills/api-conventions ./dist
"""

import sys
import zipfile
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
from quick_validate import validate_skill

SKIP_PARTS = {"__pycache__", ".DS_Store", ".git", "node_modules"}


def package_skill(skill_path, output_dir=None):
    """
    Package a skill folder into a .skill file.

    Args:
        skill_path: Path to the skill folder
        output_dir: Optional output directory for the .skill file (defaults to current directory)

    Returns:
        Path to the created .skill file, or None if error
    """
    skill_path = Path(skill_path).resolve()

    # Validate skill folder exists
    if not skill_path.exists():
        print(f"❌ Error: Skill folder not found: {skill_path}")
        return None

    if not skill_path.is_dir():
        print(f"❌ Error: Path is not a directory: {skill_path}")
        return None

    # Validate SKILL.md exists
    skill_md = skill_path / "SKILL.md"
    if not skill_md.exists():
        print(f"❌ Error: SKILL.md not found in {skill_path}")
        return None

    # Run validation before packaging
    print("校验中...")
    errors, warnings = validate_skill(skill_path)
    for warning in warnings:
        print(f"  提示: {warning}")
    if errors:
        for error in errors:
            print(f"  错误: {error}")
        print("校验未通过，先修好再打包。")
        return None
    print("校验通过\n")

    # Determine output location
    skill_name = skill_path.name
    if output_dir:
        output_path = Path(output_dir).resolve()
        output_path.mkdir(parents=True, exist_ok=True)
    else:
        output_path = Path.cwd()

    skill_filename = output_path / f"{skill_name}.skill"

    # Create the .skill file (zip format)
    try:
        with zipfile.ZipFile(skill_filename, 'w', zipfile.ZIP_DEFLATED) as zipf:
            for file_path in sorted(skill_path.rglob('*')):
                if not file_path.is_file():
                    continue
                if SKIP_PARTS & set(file_path.parts):
                    continue
                arcname = file_path.relative_to(skill_path.parent)
                zipf.write(file_path, arcname)
                print(f"  加入: {arcname}")

        print(f"\n已打包: {skill_filename}")
        return skill_filename

    except OSError as error:
        print(f"打包失败: {error}")
        return None


def main():
    if len(sys.argv) < 2 or sys.argv[1] in ("-h", "--help"):
        print("用法: package_skill.py <path/to/skill-folder> [output-directory]")
        sys.exit(1)

    skill_path = sys.argv[1]
    output_dir = sys.argv[2] if len(sys.argv) > 2 else None

    print(f"打包: {skill_path}")
    if output_dir:
        print(f"输出目录: {output_dir}")

    result = package_skill(skill_path, output_dir)
    sys.exit(0 if result else 1)


if __name__ == "__main__":
    main()
