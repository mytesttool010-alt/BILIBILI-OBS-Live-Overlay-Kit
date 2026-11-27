from pathlib import Path
import re

# ====== 每次用只需改这 4 行 ======
FOLDER = Path(r"D:\idea\obs-live-overlay-kit\src\main\resources\static\assets\pk")
PREFIX = "state1_"   # 新前缀（不要含中文和空格）
START_INDEX = 0      # 起始编号：0 代表从 00000 开始，1 代表从 00001 开始
PAD_DIGITS = 5       # 补零位数：5 -> 00000，3 -> 000
# =================================

def extract_frame_num(path: Path):
    m = re.search(r"(\d+)$", path.stem)
    return int(m.group(1)) if m else float("inf")

files = sorted(
    [p for p in FOLDER.iterdir() if p.is_file() and p.suffix.lower() in {".png", ".jpg", ".webp"}],
    key=extract_frame_num,
)

if not files:
    print("未找到图片文件！")
    raise SystemExit

plan = [
    (src, src.with_name(f"{PREFIX}{idx:0{PAD_DIGITS}d}{src.suffix.lower()}"))
    for idx, src in enumerate(files, start=START_INDEX)
]

print(f"共找到 {len(plan)} 帧，预览改名效果：")
for src, dst in plan[:5]:
    print(f"  {src.name}  -->  {dst.name}")
if len(plan) > 6:
    print("  ...")
    for src, dst in plan[-2:]:
        print(f"  {src.name}  -->  {dst.name}")

if input("\n确认执行重命名吗？(输入 y 确认): ").strip().lower() != "y":
    print("已取消。")
    raise SystemExit

# 两阶段重命名：先改临时名再改目标名，彻底防止重名冲突
temps = []
for i, (src, dst) in enumerate(plan):
    tmp = src.with_name(f"__tmp_rename_{i}__{src.suffix.lower()}")
    src.rename(tmp)
    temps.append((tmp, dst))

for tmp, dst in temps:
    tmp.rename(dst)

print(f"全部完成！共重命名 {len(plan)} 个文件。")