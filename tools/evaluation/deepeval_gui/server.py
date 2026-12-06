"""只监听本机的开发工具，静态页面和执行器共用一个进程。"""

from __future__ import annotations

import argparse
import importlib.metadata
import json
import mimetypes
import signal
import threading
import urllib.parse
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

from .engine import DEFAULT_DATA_ROOT, EXAMPLE_PATH, Runner, Store, compare_runs, load_dataset_text, validate_url
from .benchmarks import LongMemEvalLoader
from .linkagent_adapter import check_target

STATIC_ROOT = Path(__file__).with_name("static")
MAX_BODY = 64 * 1024 * 1024


def make_handler(store: Store, runner: Runner, benchmarks: LongMemEvalLoader | None = None):
    benchmarks = benchmarks or LongMemEvalLoader(store)
    class Handler(BaseHTTPRequestHandler):
        def log_message(self, *args):
            # 请求体可能包含裁判密钥，服务日志只保留启动信息，避免误输出配置。
            pass

        def send_json(self, value, status=200):
            content = json.dumps(value, ensure_ascii=False, allow_nan=False).encode("utf-8")
            self.send_response(status)
            self.send_header("Content-Type", "application/json; charset=utf-8")
            self.send_header("Content-Length", str(len(content)))
            self.send_header("Cache-Control", "no-store")
            self.send_header("X-Content-Type-Options", "nosniff")
            self.end_headers()
            self.wfile.write(content)

        def body(self):
            size = int(self.headers.get("Content-Length", "0"))
            if size <= 0 or size > MAX_BODY:
                raise ValueError("请求正文为空或超过 64MB")
            return json.loads(self.rfile.read(size).decode("utf-8"))

        def allowed_host(self):
            parsed = urllib.parse.urlsplit("http://" + self.headers.get("Host", ""))
            return parsed.hostname in {"127.0.0.1", "localhost", "::1"} and parsed.port == self.server.server_port

        def safe_origin(self):
            origin = self.headers.get("Origin")
            return not origin or origin in {f"http://127.0.0.1:{self.server.server_port}", f"http://localhost:{self.server.server_port}"}

        def do_GET(self):
            try:
                if not self.allowed_host():
                    return self.send_json({"error": "本地工具只接受本机 Host"}, 403)
                parsed = urllib.parse.urlsplit(self.path)
                parts = parsed.path.strip("/").split("/")
                query = urllib.parse.parse_qs(parsed.query)
                if parsed.path == "/api/status":
                    try:
                        version = importlib.metadata.version("deepeval")
                    except importlib.metadata.PackageNotFoundError:
                        version = None
                    return self.send_json({"framework": "DeepEval", "version": version, "active_run": runner.active, "data_directory": str(store.directory),
                                           "adapters": {"memory_adapter": {"available": True, "message": "已实现原始历史适配，请先检查隔离目标连接"}}})
                if parsed.path == "/api/example":
                    return self.send_json(json.loads(EXAMPLE_PATH.read_text(encoding="utf-8")))
                if parsed.path == "/api/benchmarks/longmemeval":
                    return self.send_json(benchmarks.snapshot())
                if parsed.path == "/api/datasets":
                    return self.send_json([{**{key: item[key] for key in ["id", "created_at", "hash"]}, "name": item["dataset"]["name"], "count": len(item["dataset"]["cases"]), "status": item["dataset"]["status"], "source": item["dataset"]["source"], "benchmark": item["dataset"].get("benchmark"), "actual_count": sum(bool(case.get("actual_output", "") and case["actual_output"].strip()) for case in item["dataset"]["cases"])} for item in store.list("datasets")])
                if len(parts) == 3 and parts[:2] == ["api", "datasets"]:
                    return self.send_json(store.read("datasets", parts[2]))
                if parsed.path == "/api/runs":
                    keys = ["id", "label", "created_at", "status", "progress", "summary", "seconds", "dataset_hash", "framework", "usage_note"]
                    return self.send_json([{key: item.get(key) for key in keys} for item in store.list("runs")])
                if len(parts) == 3 and parts[:2] == ["api", "runs"]:
                    run = store.read("runs", parts[2])
                    if query.get("view") == ["progress"]:
                        # 轮询只传概览，避免把数百题原历史每秒重复发送到浏览器。
                        case_count = len(run["dataset"]["cases"])
                        run["dataset"] = {key: value for key, value in run["dataset"].items() if key != "cases"}
                        run["dataset"]["case_count"] = case_count
                        run["results"] = [{key: value for key, value in row.items() if key not in {"turns", "memories", "compressions", "target_profile", "memory_trace", "reader_system", "reader_prompt"}} for row in run["results"]]
                    return self.send_json(run)
                if len(parts) == 5 and parts[:2] == ["api", "runs"] and parts[3] == "results":
                    index = int(parts[4])
                    rows = store.read("runs", parts[2])["results"]
                    if not 0 <= index < len(rows):
                        raise ValueError("结果序号不存在")
                    return self.send_json(rows[index])
                if parsed.path == "/api/compare":
                    return self.send_json(compare_runs(store.read("runs", query.get("baseline", [""])[0]), store.read("runs", query.get("candidate", [""])[0])))
                if parsed.path in {"/", "/index.html", "/app.js", "/style.css"}:
                    filename = "index.html" if parsed.path == "/" else parsed.path.lstrip("/")
                    path = STATIC_ROOT / filename
                    content = path.read_bytes()
                    self.send_response(200)
                    self.send_header("Content-Type", mimetypes.guess_type(filename)[0] + "; charset=utf-8")
                    self.send_header("Content-Length", str(len(content)))
                    self.send_header("Cache-Control", "no-store")
                    self.send_header("X-Content-Type-Options", "nosniff")
                    self.send_header("Content-Security-Policy", "default-src 'self'; script-src 'self'; style-src 'self'; img-src 'self' data:; connect-src 'self'; frame-ancestors 'none'")
                    self.end_headers()
                    return self.wfile.write(content)
                return self.send_json({"error": "没有这个地址"}, 404)
            except (ValueError, TypeError, KeyError, json.JSONDecodeError) as error:
                return self.send_json({"error": str(error)}, 400)
            except FileNotFoundError:
                return self.send_json({"error": "记录不存在"}, 404)
            except ConnectionError:
                # 浏览器切页或关闭会中断轮询连接，不应把正常离开打印成服务异常。
                return

        def do_POST(self):
            try:
                if not self.allowed_host() or not self.safe_origin():
                    return self.send_json({"error": "仅允许本地页面提交操作"}, 403)
                if not self.headers.get("Content-Type", "").startswith("application/json"):
                    return self.send_json({"error": "请使用 application/json"}, 415)
                parts = urllib.parse.urlsplit(self.path).path.strip("/").split("/")
                body = self.body()
                if parts == ["api", "benchmarks", "longmemeval"]:
                    return self.send_json(benchmarks.start(), 202)
                if parts == ["api", "targets", "check"]:
                    return self.send_json(check_target(validate_url(body.get("target_url", "")).removesuffix("/api")))
                if len(parts) == 4 and parts[:2] == ["api", "datasets"] and parts[3] == "subset":
                    return self.send_json(store.subset_dataset(parts[2], body.get("limit", 10)), 201)
                if parts == ["api", "datasets"]:
                    dataset = load_dataset_text(body["text"], body.get("name", "导入数据集"))
                    return self.send_json(store.save_dataset(dataset), 201)
                if parts == ["api", "runs"]:
                    return self.send_json(runner.start(store.read("datasets", body["dataset_id"]), body["config"]), 202)
                if len(parts) == 4 and parts[:2] == ["api", "runs"] and parts[3] == "cancel":
                    return self.send_json(runner.cancel(parts[2]))
                return self.send_json({"error": "没有这个操作"}, 404)
            except (ValueError, TypeError, KeyError, json.JSONDecodeError) as error:
                return self.send_json({"error": str(error)}, 400)
            except FileNotFoundError:
                return self.send_json({"error": "记录不存在"}, 404)
            except importlib.metadata.PackageNotFoundError:
                return self.send_json({"error": "当前 Python 环境未安装 DeepEval，请使用启动脚本"}, 503)
            except ConnectionError:
                return

    return Handler


def main():
    parser = argparse.ArgumentParser(description="DeepEval 本地评测 GUI")
    parser.add_argument("--port", type=int, default=8768)
    parser.add_argument("--data-dir", type=Path, default=DEFAULT_DATA_ROOT)
    parser.add_argument("--open-browser", action="store_true")
    args = parser.parse_args()
    store = Store(args.data_dir)
    runner = Runner(store)
    benchmarks = LongMemEvalLoader(store)
    server = ThreadingHTTPServer(("127.0.0.1", args.port), make_handler(store, runner, benchmarks))
    benchmarks.start()

    def stop(*args):
        # shutdown 必须从另一个线程调用，否则会等待自己退出而卡住。
        threading.Thread(target=server.shutdown, daemon=True).start()

    signal.signal(signal.SIGINT, stop)
    if hasattr(signal, "SIGTERM"):
        signal.signal(signal.SIGTERM, stop)
    print(f"DeepEval GUI: http://127.0.0.1:{server.server_port}", flush=True)
    print(f"数据与结果: {store.directory}", flush=True)
    if args.open_browser:
        import webbrowser
        threading.Timer(0.5, lambda: webbrowser.open(f"http://127.0.0.1:{server.server_port}")).start()
    try:
        server.serve_forever(poll_interval=0.25)
    finally:
        benchmarks.close()
        runner.close()
        server.server_close()


if __name__ == "__main__":
    main()
