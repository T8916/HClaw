"""Mock OpenAI-compatible chat/completions 服务, 用于验证氢Claw Android 的 HTTP 模型后端.

用法:
    python tests/mock_llm_server.py --port 18080 --reply '{"action":"tap","params":{"target":"测试靶"}}'

- 校验请求里是否带 grammar (llama-server 模式) 或 response_format=json_object (降级模式)
- 把收到的请求摘要追加到 .tools/mock_llm_requests.jsonl, 便于断言
- 模拟器访问宿主机: http://10.0.2.2:<port>/v1
"""

from __future__ import annotations

import argparse
import json
import os
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

DEFAULT_REPLY = '{"action":"ui_dump","params":{}}'
LOG_PATH = os.environ.get("MOCK_LLM_LOG", ".tools/mock_llm_requests.jsonl")


def main() -> None:
    ap = argparse.ArgumentParser()
    ap.add_argument("--port", type=int, default=18080)
    ap.add_argument("--host", default="127.0.0.1")
    ap.add_argument("--reply", default=DEFAULT_REPLY)
    args = ap.parse_args()

    class Handler(BaseHTTPRequestHandler):
        def do_POST(self) -> None:  # noqa: N802
            n = int(self.headers.get("Content-Length", "0"))
            raw = self.rfile.read(n).decode("utf-8", "replace")
            try:
                body = json.loads(raw)
            except Exception:
                body = {}
            msgs = body.get("messages") or []
            prompt = msgs[-1].get("content", "") if msgs else ""
            rec = {
                "ts": time.strftime("%H:%M:%S"),
                "path": self.path,
                "model": body.get("model"),
                "has_grammar": "grammar" in body,
                "grammar_len": len(body.get("grammar") or ""),
                "response_format": body.get("response_format"),
                "prompt_tail": prompt[-120:],
                "reply": args.reply,
            }
            try:
                with open(LOG_PATH, "a", encoding="utf-8") as f:
                    f.write(json.dumps(rec, ensure_ascii=False) + "\n")
            except Exception:
                pass

            out = {
                "id": "mock-1",
                "object": "chat.completion",
                "choices": [{
                    "index": 0,
                    "message": {"role": "assistant", "content": args.reply},
                    "finish_reason": "stop",
                }],
            }
            data = json.dumps(out, ensure_ascii=False).encode("utf-8")
            self.send_response(200)
            self.send_header("Content-Type", "application/json")
            self.send_header("Content-Length", str(len(data)))
            self.end_headers()
            self.wfile.write(data)

        def log_message(self, *a) -> None:  # noqa: D401
            pass

    srv = ThreadingHTTPServer((args.host, args.port), Handler)
    print(f"mock llm server on http://{args.host}:{args.port}/v1 reply={args.reply}", flush=True)
    srv.serve_forever()


if __name__ == "__main__":
    main()
