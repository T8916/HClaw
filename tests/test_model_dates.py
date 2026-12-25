"""模型发布日表与两侧目录的一致性（v0.15.0）。

守三件事：
1. Kotlin `ModelDates.kt` 与 Python `hclaw/model_dates.py` 的 id → 日期完全一致（逐条比对，
   不是数量比对——数量相同但错位这种错误必须被抓到）。
2. 日期覆盖 GGUF（ModelMirror.kt）与 ONNX（OnnxCatalog.kt）全部档位，缺一条即失败。
3. 日期格式是 `YYYY-MM-DD` 且落在合理区间（2023-01-01 ~ 今天之后一年），防止手滑写成 2204。
"""

from __future__ import annotations

import datetime as _dt
import re
from pathlib import Path

from hclaw import model_dates

ROOT = Path(__file__).resolve().parents[1]
APP = ROOT / "android" / "app" / "src" / "main" / "java" / "com" / "hydrogenclaw" / "app"

_KT_ENTRY = re.compile(r'^\s*"([a-z0-9.\-]+)"\s+to\s+"(\d{4}-\d{2}-\d{2})"\s*,?\s*$', re.M)
_KT_ID = re.compile(r'^\s*id = "([a-z0-9.\-]+)"\s*,\s*$', re.M)


def _kt_table(path: Path) -> dict[str, str]:
    return dict(_KT_ENTRY.findall(path.read_text(encoding="utf-8")))


def _kt_ids(path: Path) -> list[str]:
    return _KT_ID.findall(path.read_text(encoding="utf-8"))


def test_kotlin_and_python_tables_are_identical() -> None:
    kt = _kt_table(APP / "ModelDates.kt")
    py = model_dates.MODEL_DATES
    assert kt, "没能从 ModelDates.kt 解析出任何条目，正则可能已失效"
    assert set(kt) == set(py), (
        f"仅 Kotlin 有：{sorted(set(kt) - set(py))}；仅 Python 有：{sorted(set(py) - set(kt))}"
    )
    mismatched = {k: (kt[k], py[k]) for k in kt if kt[k] != py[k]}
    assert not mismatched, f"日期不一致：{mismatched}"


def test_every_catalog_entry_has_a_date() -> None:
    dates = set(model_dates.MODEL_DATES)
    gguf = _kt_ids(APP / "ModelMirror.kt")
    onnx = _kt_ids(APP / "OnnxCatalog.kt")
    assert len(gguf) >= 25 and len(onnx) >= 13, "目录规模异常，先确认正则/"
    missing = [i for i in gguf + onnx if i not in dates]
    assert not missing, f"这些档位没有发布日期：{missing}"
    extra = dates - set(gguf) - set(onnx)
    assert not extra, f"日期表里有目录中不存在的 id：{sorted(extra)}"


def test_dates_are_sane() -> None:
    lo = _dt.date(2023, 1, 1)
    hi = _dt.date.today() + _dt.timedelta(days=365)
    for mid, raw in model_dates.MODEL_DATES.items():
        d = _dt.date.fromisoformat(raw)
        assert lo <= d <= hi, f"{mid} 的日期 {raw} 超出合理区间"


def test_unknown_id_does_not_guess() -> None:
    assert model_dates.of("no-such-model") == "—"
    assert model_dates.label("no-such-model") == "发布 —"
    assert model_dates.format_label("no-such-model") == ""


def test_labels_carry_publication_date() -> None:
    assert model_dates.label("qwen2.5-0.5b-q4km") == "发布 2024-09-17"
