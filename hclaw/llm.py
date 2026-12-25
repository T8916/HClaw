"""可插拔 LLM 后端: 模型是可选组件, 骨架默认零依赖.

设计目标 (来自用户要求 "把软件的模型设置为可选, 方便测试"):
  - 默认 ScriptedLLM: 不加载任何模型, 按脚本返回, 用于跑通逻辑链路.
  - LlamaCppLLM: 本地 GGUF, llama-cpp-python 为可选依赖, 延迟导入,
    没装也不会影响 import 本包.
  - HttpLLM: 走 OpenAI 兼容 /v1/chat/completions, 可连 Ollama /
    llama-server / LM Studio, 只依赖标准库.

GBNF grammar 的传递:
  - ScriptedLLM: 仅记录, 便于测试断言.
  - LlamaCppLLM: 传给 llama.cpp 的 grammar 参数 (真约束解码).
  - HttpLLM: llama-server 支持 grammar 字段; Ollama 不支持 GBNF,
    此时降级为 response_format=json_object, 靠 Agent 侧解析兜底.
"""

from __future__ import annotations

import json
from typing import Any, Protocol
from urllib import request as urlrequest
from urllib.error import URLError


class LLM(Protocol):
    """LLM 后端协议. 所有实现必须支持 generate(prompt, grammar)."""

    def generate(self, prompt: str, grammar: str) -> str: ...
    def chat(self, prompt: str) -> str: ...
    def describe(self) -> str: ...


# ---------------------------------------------------------------------------
# 1. 脚本后端 (默认, 零依赖)
# ---------------------------------------------------------------------------

class ScriptedLLM:
    """按预设脚本逐条返回. 不加载模型, 用于骨架自检和单元测试."""

    def __init__(self, outputs: list[str] | None = None):
        self.outputs = list(outputs or [])
        self.calls = 0
        self.last_grammar = ""
        self.last_prompt = ""

    def generate(self, prompt: str, grammar: str) -> str:
        self.last_prompt = prompt
        self.last_grammar = grammar
        if not self.outputs:
            return '{"action": "ui_dump", "params": {}}'
        out = self.outputs.pop(0) if len(self.outputs) > 1 else self.outputs[0]
        self.calls += 1
        return out

    def chat(self, prompt: str) -> str:
        """自由文本对话 (v0.3.0): 不约束 JSON/grammar, 模型直接说人话 (镜像 Android LLM.chat)."""
        self.last_prompt = prompt
        self.last_grammar = ""
        if not self.outputs:
            return ""
        out = self.outputs.pop(0) if len(self.outputs) > 1 else self.outputs[0]
        self.calls += 1
        return out

    def describe(self) -> str:
        return f"scripted(calls={self.calls}, queued={len(self.outputs)})"


# ---------------------------------------------------------------------------
# 2. llama.cpp 本地后端 (可选依赖)
# ---------------------------------------------------------------------------

class LlamaCppLLM:
    """本地 GGUF 推理. llama-cpp-python 延迟导入, 未安装时给出明确提示.

    用法:
        llm = LlamaCppLLM(
            model_path="/models/MiniCPM5-2B-Q4_K_M.gguf",
            n_ctx=4096, n_gpu_layers=99, threads=4,
        )
    """

    def __init__(
        self,
        model_path: str,
        n_ctx: int = 4096,
        n_gpu_layers: int = 0,
        threads: int = 4,
        temperature: float = 0.0,
        max_tokens: int = 128,
    ):
        self.model_path = model_path
        self.n_ctx = n_ctx
        self.n_gpu_layers = n_gpu_layers
        self.threads = threads
        self.temperature = temperature
        self.max_tokens = max_tokens
        self.calls = 0
        self.last_grammar = ""
        self._model: Any = None
        self._Grammar: Any = None
        self._load()

    def _load(self) -> None:
        try:
            from llama_cpp import Llama, LlamaGrammar
        except ImportError as e:
            raise RuntimeError(
                "LlamaCppLLM 需要 llama-cpp-python。安装:\n"
                "  pip install llama-cpp-python\n"
                "或改用不依赖模型的脚本后端 (默认):\n"
                "  python -m hclaw.cli demo --llm scripted\n"
                "或走 HTTP 后端连接 Ollama / llama-server:\n"
                "  python -m hclaw.cli demo --llm http --base-url http://127.0.0.1:8080/v1"
            ) from e
        self._Grammar = LlamaGrammar
        self._model = Llama(
            model_path=self.model_path,
            n_ctx=self.n_ctx,
            n_gpu_layers=self.n_gpu_layers,
            n_threads=self.threads,
            verbose=False,
        )

    def generate(self, prompt: str, grammar: str) -> str:
        self.last_grammar = grammar
        self.calls += 1
        kwargs: dict[str, Any] = {
            "temperature": self.temperature,
            "max_tokens": self.max_tokens,
        }
        # grammar 是 llama.cpp 原生约束解码; 构造失败时降级为无 grammar,
        # 靠 Agent 侧 JSON 解析兜底, 不让整个链路崩掉.
        if grammar and self._Grammar is not None:
            try:
                kwargs["grammar"] = self._Grammar.from_string(grammar)
            except Exception:  # noqa: BLE001 - grammar 版本差异要能降级
                pass
        out = self._model.create_completion(prompt, **kwargs)
        return out["choices"][0]["text"]

    def chat(self, prompt: str) -> str:
        """自由文本对话 (v0.3.0): 不带 grammar, 温度 0.7 更像人话."""
        self.last_grammar = ""
        self.calls += 1
        out = self._model.create_completion(
            prompt, temperature=max(0.7, self.temperature), max_tokens=160
        )
        return out["choices"][0]["text"]

    def describe(self) -> str:
        return (f"llamacpp(model={self.model_path}, ctx={self.n_ctx}, "
                f"ngl={self.n_gpu_layers}, calls={self.calls})")


# ---------------------------------------------------------------------------
# 3. HTTP 后端 (标准库, 连 Ollama / llama-server / LM Studio)
# ---------------------------------------------------------------------------

class HttpLLM:
    """OpenAI 兼容 chat completions 后端.

    用法:
        # llama-server (支持 GBNF grammar)
        llm = HttpLLM(base_url="http://127.0.0.1:8080/v1", model="local")
        # Ollama (不支持 GBNF, 自动降级 json_object)
        llm = HttpLLM(base_url="http://127.0.0.1:11434/v1", model="qwen2.5:3b")
    """

    def __init__(
        self,
        base_url: str = "http://127.0.0.1:8080/v1",
        model: str = "local",
        supports_grammar: bool = True,
        temperature: float = 0.0,
        max_tokens: int = 128,
        timeout: float = 120.0,
        api_key: str = "",
    ):
        self.base_url = base_url.rstrip("/")
        self.model = model
        self.supports_grammar = supports_grammar
        self.temperature = temperature
        self.max_tokens = max_tokens
        self.timeout = timeout
        self.api_key = api_key
        self.calls = 0
        self.last_grammar = ""
        self.last_used_grammar = False

    def generate(self, prompt: str, grammar: str) -> str:
        self.last_grammar = grammar
        self.calls += 1

        body: dict[str, Any] = {
            "model": self.model,
            "messages": [{"role": "user", "content": prompt}],
            "temperature": self.temperature,
            "max_tokens": self.max_tokens,
        }
        # llama-server 接受顶层 grammar 字段; Ollama 等不支持的用 json_object 兜底
        if self.supports_grammar and grammar:
            body["grammar"] = grammar
            self.last_used_grammar = True
        else:
            body["response_format"] = {"type": "json_object"}
            self.last_used_grammar = False

        url = f"{self.base_url}/chat/completions"
        data = json.dumps(body).encode("utf-8")
        headers = {"Content-Type": "application/json"}
        if self.api_key:
            headers["Authorization"] = f"Bearer {self.api_key}"
        req = urlrequest.Request(url, data=data, headers=headers, method="POST")
        try:
            with urlrequest.urlopen(req, timeout=self.timeout) as resp:
                payload = json.loads(resp.read().decode("utf-8"))
        except URLError as e:
            raise RuntimeError(
                f"无法连接 LLM 服务 {url}: {e}。\n"
                "请先启动 llama-server 或 Ollama, 或改用默认脚本后端:\n"
                "  python -m hclaw.cli demo --llm scripted"
            ) from e

        return payload["choices"][0]["message"]["content"]

    def chat(self, prompt: str) -> str:
        """自由文本对话 (v0.3.0): 不带 grammar / response_format, 温度 0.7 更像人话."""
        self.last_grammar = ""
        self.calls += 1
        body: dict[str, Any] = {
            "model": self.model,
            "messages": [{"role": "user", "content": prompt}],
            "temperature": 0.7,
            "max_tokens": 160,
        }
        url = f"{self.base_url}/chat/completions"
        data = json.dumps(body).encode("utf-8")
        headers = {"Content-Type": "application/json"}
        if self.api_key:
            headers["Authorization"] = f"Bearer {self.api_key}"
        req = urlrequest.Request(url, data=data, headers=headers, method="POST")
        try:
            with urlrequest.urlopen(req, timeout=self.timeout) as resp:
                payload = json.loads(resp.read().decode("utf-8"))
        except URLError as e:
            raise RuntimeError(f"无法连接 LLM 服务 {url}: {e}") from e
        return payload["choices"][0]["message"]["content"]

    def describe(self) -> str:
        return (f"http(url={self.base_url}, model={self.model}, "
                f"grammar={self.last_used_grammar}, calls={self.calls})")


# ---------------------------------------------------------------------------
# 工厂: 根据后端名构造
# ---------------------------------------------------------------------------

def build_llm(kind: str = "scripted", **kwargs: Any) -> LLM:
    """按名称构造后端. kind: scripted / llamacpp / http."""
    factories = {
        "scripted": lambda: ScriptedLLM(kwargs.get("outputs")),
        "llamacpp": lambda: LlamaCppLLM(
            model_path=kwargs["model_path"],
            n_ctx=kwargs.get("n_ctx", 4096),
            n_gpu_layers=kwargs.get("n_gpu_layers", 0),
            threads=kwargs.get("threads", 4),
        ),
        "http": lambda: HttpLLM(
            base_url=kwargs.get("base_url", "http://127.0.0.1:8080/v1"),
            model=kwargs.get("model", "local"),
            supports_grammar=kwargs.get("supports_grammar", True),
        ),
    }
    if kind not in factories:
        raise ValueError(f"未知 LLM 后端: {kind}, 可选: {', '.join(factories)}")
    return factories[kind]()


# ---------------------------------------------------------------------------
# 模型档位推荐 (按可用内存, v0.1.0) — 对齐 Android 侧 ModelAdvisor
# ---------------------------------------------------------------------------

def recommend_model_size(avail_mem_mb: int) -> dict:
    """按可用内存给出推荐 GGUF 文件大小上限 (MB) 与级别.

    经验规则: 权重文件 <= 可用内存的一半 (其余留给系统 / KV cache / 应用), 下限 600MB.
    例: 可用 6.5GB → 3.2GB (3B~4B 级 Q4); 可用 4.5GB → 2.2GB (1.5B~2B 级); 可用 1.8GB → 900MB (0.5B 级).
    """
    max_mb = max(600, int(avail_mem_mb * 0.5))
    if max_mb < 1000:
        tier = "0.5B"
    elif max_mb < 1900:
        tier = "1.5B~2B"
    elif max_mb < 4000:
        tier = "3B~4B"
    else:
        tier = "7B"
    return {"max_mb": max_mb, "tier": tier}


def fits_memory(file_size_mb: int, avail_mem_mb: int) -> bool:
    """GGUF 文件大小是否在可用内存的推荐范围内 (Q4_K_M)."""
    return file_size_mb <= recommend_model_size(avail_mem_mb)["max_mb"]
