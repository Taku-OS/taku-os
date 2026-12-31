# SPDX-License-Identifier: Apache-2.0
"""The TSX projects under examples/, as every check of them builds them."""
import re
from pathlib import Path

REPO = Path(__file__).resolve().parents[3]
EXAMPLES = REPO / "system/nsh-genui/examples"
FONTS = REPO / "system/design-system/res/font"


def project_files(root):
    """Each path of a project and the file it has. A font it imports from `./fonts/` is the design system's, which keeps the only copy."""
    files = {path.relative_to(root).as_posix(): path for path in sorted(root.rglob("*")) if path.is_file()}
    fonts = re.findall(r'from "\./fonts/([\w-]+\.ttf)"', files["App.tsx"].read_text(encoding="utf-8"))
    return files | {f"fonts/{name}": FONTS / name for name in fonts}
