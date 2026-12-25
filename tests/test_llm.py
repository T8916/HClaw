"""可插拔 LLM 后端测试: 模型可选, 默认零依赖."""

import json
import threading
from http.server import BaseHTTPRequestHandler, HTTPServer

import pytest

from hclaw.llm import LLM, ScriptedLLM, HttpLLM, LlamaCppLLM, build_llm
from hclaw.agent import Agent
from hclaw.profile import DeviceSpec, BandwidthClass, UFSVersion, profile_device
from hclaw.tools import ToolRegistry
from hclaw.cli import DemoBackend


# ---- 脚本后端 (默认) -------------------------------------------------------

def test_scripted_is_default_and_records_grammar():
    llm = build_llm("scripted")
    assert isinstance(llm, ScriptedLLM)
    out = llm.generate("prompt", "root ::= call")
    assert "action" in out
    assert llm.last_grammar == "root ::= call"
    assert "scripted" in llm.describe()


def test_scripted_outputs_dequeue():
    llm = ScriptedLLM(["a", "b"])
    assert llm.generate("", "") == "a"
    # 最后一个输出会保留重复 (demo 里让多步都用同一条)
    assert llm.generate("", "") == "b"
    assert llm.generate("", "") == "b"
    # 空队列时返回默认 ui_dump
    empty = ScriptedLLM()
    assert "ui_dump" in empty.generate("", "")


def test_scripted_satisfies_protocol():
    llm: LLM = ScriptedLLM()
    assert hasattr(llm, "generate") and hasattr(llm, "describe")


# ---- 工厂与可选依赖 --------------------------------------------------------

def test_unknown_backend_raises():
    with pytest.raises(ValueError, match="未知 LLM 后端"):
        build_llm("bogus")


def test_llamacpp_missing_dependency_gives_hint(monkeypatch):
    """未装 llama-cpp-python 时应给明确提示, 而不是 ImportError 崩溃."""
    import builtins
    real_import = builtins.__import__

    def fake_import(name, *a, **kw):
        if name == "llama_cpp":
            raise ImportError("no module")
        return real_import(name, *a, **kw)

    monkeypatch.setattr(builtins, "__import__", fake_import)
    with pytest.raises(RuntimeError, match="llama-cpp-python"):
        LlamaCppLLM("/no/such.gguf")


# ---- HTTP 后端 (mock 服务) -------------------------------------------------

@pytest.fixture
def mock_llm_server():
    captured = {}

    class H(BaseHTTPRequestHandler):
        def do_POST(self):
            n = int(self.headers["Content-Length"])
            captured["body"] = json.loads(self.rfile.read(n))
            out = {"choices": [{"message": {"content": '{"action":"ui_dump","params":{}}'}}]}
            data = json.dumps(out).encode()
            self.send_response(200)
            self.send_header("Content-Type", "application/json")
            self.send_header("Content-Length", str(len(data)))
            self.end_headers()
            self.wfile.write(data)

        def log_message(self, *a):
            pass

    srv = HTTPServer(("127.0.0.1", 0), H)
    threading.Thread(target=srv.serve_forever, daemon=True).start()
    yield f"http://127.0.0.1:{srv.server_port}/v1", captured
    srv.shutdown()


def test_http_passes_grammar(mock_llm_server):
    url, captured = mock_llm_server
    llm = HttpLLM(base_url=url, supports_grammar=True)
    out = llm.generate("prompt", "root ::= call")
    assert captured["body"]["grammar"] == "root ::= call"
    assert llm.last_used_grammar is True
    assert "ui_dump" in out


def test_http_ollama_falls_back_to_json_object(mock_llm_server):
    url, captured = mock_llm_server
    llm = HttpLLM(base_url=url, supports_grammar=False)
    llm.generate("prompt", "root ::= call")
    assert captured["body"]["response_format"] == {"type": "json_object"}
    assert "grammar" not in captured["body"]
    assert llm.last_used_grammar is False


def test_http_connection_error_gives_hint():
    llm = HttpLLM(base_url="http://127.0.0.1:1/v1", timeout=1.0)
    with pytest.raises(RuntimeError, match="无法连接"):
        llm.generate("prompt", "")


# ---- 端到端: 不同后端驱动同一个 Agent -------------------------------------

def _agent_with(llm):
    p = profile_device(DeviceSpec("SM8250", 4700, BandwidthClass.LPDDR4X,
                                  UFSVersion.UFS31, npu_gen=1))
    return Agent(p, ToolRegistry(), DemoBackend(), llm, confirm_cb=lambda a, pr: True)


def test_agent_works_with_scripted():
    agent = _agent_with(ScriptedLLM(['{"action": "tap", "params": {"target": "按钮"}}']))
    r = agent.step()
    assert r.success and r.action == "tap"


def test_agent_works_with_http(mock_llm_server):
    url, _ = mock_llm_server
    agent = _agent_with(HttpLLM(base_url=url, supports_grammar=True))
    r = agent.step()
    assert r.success and r.action == "ui_dump"
