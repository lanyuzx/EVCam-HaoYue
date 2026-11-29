#!/usr/bin/env bash
# 重新生成 references/file-index.md（按包分组的类索引）—— macOS/Linux 版。
# 扫描 app/src/main/java/com/kooo/evcam 下所有 .java，提取类名、行数和类注释首行，
# 输出 markdown 表格。类注释优先取紧邻的 /** ... */，其次取上方 5 行内的 // 注释。
# 默认仓库根 = 本脚本所在目录向上 4 级（即 scripts -> evcam-dev -> skills -> .opencode -> 仓库根）。
# 用法: bash .opencode/skills/evcam-dev/scripts/gen-file-index.sh [项目根目录（可选）]
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT="${1:-$(cd "$SCRIPT_DIR/../../../../" && pwd)}"
OUT="${2:-$SCRIPT_DIR/../references/file-index.md}"

SRC="$ROOT/app/src/main/java/com/kooo/evcam"
if [ ! -d "$SRC" ]; then
  echo "source dir not found: $SRC" >&2
  exit 1
fi

python3 - "$SRC" "$OUT" <<'PYEOF'
import os, re, sys, datetime

src = sys.argv[1]
out = sys.argv[2]

class_re = re.compile(r'^\s*(?:(?:public|final|abstract|static|strictfp)\s+)*(?:class|interface|enum|@interface)\s+[A-Za-z_]\w*')
comment_re = re.compile(r'^\s*//\s*(\S.*)$')
line_re = re.compile(r'^\s*(?:\*|//|@)')
star_re = re.compile(r'^\s*/\*\*')
one_line_re = re.compile(r'^\s*//\s*(\S.*)$')

entries = []
for dirpath, dirnames, filenames in os.walk(src):
    dirnames.sort()
    for fn in sorted(filenames):
        if not fn.endswith('.java'):
            continue
        path = os.path.join(dirpath, fn)
        with open(path, encoding='utf-8', errors='replace') as fh:
            lines = fh.read().splitlines()
        if not lines:
            continue
        class_idx = None
        for i, line in enumerate(lines):
            if class_re.match(line):
                class_idx = i
                break
        if class_idx is None:
            continue
        summary = ''
        js = None
        limit = max(0, class_idx - 80)
        for i in range(class_idx - 1, limit - 1, -1):
            if star_re.match(lines[i]):
                js = i
                break
            if lines[i].strip() and not line_re.match(lines[i]):
                break
        if js is not None:
            for i in range(js, class_idx):
                t = lines[i]
                t = re.sub(r'^\s*/\*\*', '', t)
                t = re.sub(r'^\s*\*/', '', t)
                t = re.sub(r'^\s*\*\s?', '', t)
                t = t.strip()
                if not t:
                    continue
                if t.startswith('@'):
                    break
                summary = t
                break
        if not summary.strip():
            limit2 = max(0, class_idx - 6)
            for i in range(class_idx - 1, limit2 - 1, -1):
                m = one_line_re.match(lines[i])
                if m:
                    summary = m.group(1).strip()
                    break
                if lines[i].strip():
                    break
        if not summary.strip():
            summary = '—'
        summary = summary.replace('|', '\\|')
        rel = os.path.relpath(os.path.dirname(path), src).replace(os.sep, '/')
        if rel == '.':
            rel = '(root)'
        entries.append((rel, fn[:-5], len(lines), summary))

entries.sort(key=lambda e: (e[0] if e[0] != '(root)' else '', e[1]))
total_loc = sum(e[2] for e in entries)
stamp = datetime.datetime.now().strftime('%Y-%m-%d %H:%M')

parts = []
parts.append('# 文件索引')
parts.append('')
parts.append('> 自动生成，请勿手改：`bash .opencode/skills/evcam-dev/scripts/gen-file-index.sh`（Windows: `powershell -NoProfile -ExecutionPolicy Bypass -File .opencode/skills/evcam-dev/scripts/gen-file-index.ps1`）')
parts.append('>')
parts.append('> 生成时间 %s ｜ 共 **%d** 个类 / **%d** 行' % (stamp, len(entries), total_loc))
parts.append('')

groups = {}
for rel, name, loc, summary in entries:
    groups.setdefault(rel, []).append((name, loc, summary))

for rel in sorted(groups, key=lambda r: ('' if r == '(root)' else r)):
    rows = groups[rel]
    parts.append('## %s' % rel)
    parts.append('')
    parts.append('| 类 | 行数 | 职责 |')
    parts.append('|---|---:|---|')
    for name, loc, summary in sorted(rows, key=lambda x: (-x[1], x[0])):
        parts.append('| `%s` | %d | %s |' % (name, loc, summary))
    parts.append('')

with open(out, 'w', encoding='utf-8') as fh:
    fh.write('\n'.join(parts))

print('[OK] %d classes / %d lines -> %s' % (len(entries), total_loc, out))
PYEOF
