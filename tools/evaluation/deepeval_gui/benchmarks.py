"""下载固定版本的官方数据，首次打开工具即可审阅现成题目。"""

from __future__ import annotations

import copy
import hashlib
import json
import threading
import time
import urllib.request
from pathlib import Path

from .engine import Cancelled, Store, dataset_digest, normalize_dataset

SPEC = {
    "name": "LongMemEval · oracle · 官方 500 题",
    "variant": "oracle",
    "revision": "98d7416c24c778c2fee6e6f3006e7a073259d48f",
    "sha256": "821a2034d219ab45846873dd14c14f12cfe7776e73527a483f9dac095d38620c",
    "size": 15388478,
    "count": 500,
    "source_url": "https://huggingface.co/datasets/xiaowu0162/longmemeval-cleaned",
    "download_url": "https://huggingface.co/datasets/xiaowu0162/longmemeval-cleaned/resolve/98d7416c24c778c2fee6e6f3006e7a073259d48f/longmemeval_oracle.json",
}
VARIANT_NOTE = "oracle 仅保留证据会话，用于先检查问答与记忆链路；不能代替含长历史干扰的 S/M 版。"
LICENSE_PATH = Path(__file__).with_name("datasets") / "LONGMEMEVAL_LICENSE.txt"


def cache_path(store: Store) -> Path:
    return store.directory / "benchmarks" / f"longmemeval_oracle-{SPEC['revision']}.json"


def read_official_dataset(path: Path) -> dict:
    content = path.read_bytes()
    if len(content) != SPEC["size"]:
        raise ValueError("LongMemEval 文件大小不符，下载可能尚未完成")
    if hashlib.sha256(content).hexdigest() != SPEC["sha256"]:
        raise ValueError("LongMemEval SHA256 不符，拒绝把改动数据当作固定官方版本")
    raw = json.loads(content)
    if not isinstance(raw, list) or len(raw) != SPEC["count"]:
        raise ValueError("LongMemEval 题目数量与固定版本不符")
    dataset = normalize_dataset(raw, SPEC["name"])
    dataset["description"] = (
        f"官方 cleaned LongMemEval oracle，{len(raw)} 道现成题目，包含原始历史、日期、证据与标准答案。"
        "无需手工编题。原文件不含被测系统回答；载入数据不会调用模型。" + VARIANT_NOTE
    )
    dataset["benchmark"] = {**copy.deepcopy(SPEC), "id": "longmemeval", "license": "MIT", "variant_note": VARIANT_NOTE}
    for original, case in zip(raw, dataset["cases"]):
        # 官方答案包含整数，保留原类型便于核对；评分字段仍统一为文本。
        case["benchmark_answer"] = copy.deepcopy(original["answer"])
        case["is_abstention"] = case["id"].endswith("_abs")
    dataset["benchmark"]["verified_dataset_hash"] = dataset_digest(dataset)
    return dataset


def _download(store: Store, cancelled: threading.Event) -> dict:
    target = cache_path(store)
    target.parent.mkdir(parents=True, exist_ok=True)
    temporary = target.with_suffix(".part")
    started = time.monotonic()
    received = 0
    try:
        request = urllib.request.Request(SPEC["download_url"], headers={"Accept": "application/json", "User-Agent": "LinkAgent-Local-Evaluation"})
        with urllib.request.urlopen(request, timeout=15) as response, temporary.open("wb") as output:
            while True:
                if cancelled.is_set():
                    raise Cancelled()
                if time.monotonic() - started > 120:
                    raise TimeoutError("官方下载超过两分钟，请检查网络后重试")
                block = response.read(1024 * 1024)
                if not block:
                    break
                received += len(block)
                if received > SPEC["size"]:
                    raise ValueError("官方下载内容超过固定文件大小")
                output.write(block)
        dataset = read_official_dataset(temporary)
        if cancelled.is_set():
            raise Cancelled()
        temporary.replace(target)
        return dataset
    finally:
        if temporary.exists():
            temporary.unlink()


def install_longmemeval(store: Store, cancelled: threading.Event | None = None) -> dict:
    cancelled = cancelled or threading.Event()
    if cancelled.is_set():
        raise Cancelled()
    dataset = None
    target = cache_path(store)
    if target.exists():
        try:
            dataset = read_official_dataset(target)
        except (ValueError, UnicodeError):
            # 损坏缓存不能作为原版继续使用；新下载校验通过后才替换它。
            pass
    if dataset is None:
        dataset = _download(store, cancelled)
    if cancelled.is_set():
        raise Cancelled()
    if LICENSE_PATH.exists():
        (target.parent / "LONGMEMEVAL_LICENSE.txt").write_bytes(LICENSE_PATH.read_bytes())
    expected_hash = dataset_digest(dataset)
    for record in store.list("datasets"):
        existing = record["dataset"]
        if ((existing.get("benchmark") or {}).get("revision") == SPEC["revision"]
                and record["hash"] == expected_hash and dataset_digest(existing) == expected_hash):
            if existing["benchmark"].get("verified_dataset_hash") != expected_hash:
                # 旧版已载入同一原文件，只补核验元数据，不改题目、答案或历史引用。
                existing["benchmark"]["verified_dataset_hash"] = expected_hash
                store.write("datasets", record["id"], record)
            return record
    # 同名编辑稿留在原处。题目或答案有改动时，新建原版快照，不能覆盖作者数据。
    return store.save_dataset(dataset)


class LongMemEvalLoader:
    def __init__(self, store: Store):
        self.store = store
        self.lock = threading.RLock()
        self.cancelled = threading.Event()
        self.thread: threading.Thread | None = None
        self.state = {
            "status": "idle", "dataset_id": None, "case_count": 0, "variant": SPEC["variant"],
            "message": "启动后自动载入官方 LongMemEval，无需手工添加题目。",
            "source_url": SPEC["source_url"], "variant_note": VARIANT_NOTE,
        }

    def snapshot(self) -> dict:
        with self.lock:
            return copy.deepcopy(self.state)

    def start(self) -> dict:
        with self.lock:
            if (self.thread and self.thread.is_alive()) or self.state["status"] == "ready":
                return self.snapshot()
            self.cancelled.clear()
            self.state.update(status="loading", message="正在读取官方数据；首次使用会下载约 15 MB，不调用模型。")
            self.thread = threading.Thread(target=self._load, name="longmemeval-import", daemon=True)
            self.thread.start()
            return self.snapshot()

    def _load(self):
        try:
            record = install_longmemeval(self.store, self.cancelled)
            with self.lock:
                self.state.update(status="ready", dataset_id=record["id"], case_count=len(record["dataset"]["cases"]),
                                  message="官方数据已载入，历史、问题与标准答案齐全；被测回答需在评测阶段生成。")
        except Cancelled:
            with self.lock:
                self.state.update(status="idle", message="已停止载入数据")
        except Exception as error:
            with self.lock:
                self.state.update(status="error", message="官方数据载入失败，可重试：" + str(error))

    def close(self):
        self.cancelled.set()
        if self.thread:
            self.thread.join(timeout=17)
