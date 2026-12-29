#!/usr/bin/env python3
"""在空白目录中执行实际编译的转换器。无需模型、互联网或凭据。"""
from pathlib import Path
from tempfile import TemporaryDirectory
import json
import subprocess
import sys
import unittest

BINARY = Path(sys.argv.pop(1)).resolve()
MODEL = "deepseek-flash"
TOOL = {"name": "lookup", "description": "合成测试",
        "parameters": {"type": "object", "properties": {"key": {"type": "string"}}}}
MESSAGES = [{"role": "user", "content": "请查询测试值"}]
SAMPLES = {
    "chat": {"model": MODEL, "stream": True, "messages": MESSAGES,
             "tools": [{"type": "function", "function": TOOL}]},
    "messages": {"model": MODEL, "stream": True, "max_tokens": 256, "messages": MESSAGES,
                 "tools": [{"name": "lookup", "description": "合成测试", "input_schema": TOOL["parameters"]}]},
    "responses": {"model": MODEL, "stream": True, "input": MESSAGES,
                  "tools": [{"type": "function", **TOOL}]},
    "gemini": {"contents": [{"role": "user", "parts": [{"text": "请查询测试值"}]}],
               "tools": [{"functionDeclarations": [TOOL]}]}
}


class CoreTest(unittest.TestCase):
    def call(self, source, mode, body=None, version=1, valid=True):
        header = dict(version=version, model=MODEL, mode=mode, stream=True, **{"from": source})
        if body is None:
            body = SAMPLES[source]
        raw = body if isinstance(body, bytes) else json.dumps(body).encode()
        with TemporaryDirectory() as directory:
            result = subprocess.run([str(BINARY)], cwd=directory, timeout=15, capture_output=True,
                                    env={"HOME": directory, "MAGPIE_NO_KEYCHAIN": "1",
                                         "MAGPIE_NO_ACCOUNTS": "1", "GOMAXPROCS": "2"},
                                    input=json.dumps(header).encode() + b"\n" + raw)
            self.assertEqual([], list(Path(directory).iterdir()))
        self.assertEqual(b"", result.stderr)
        if not valid:
            self.assertEqual(65, result.returncode)
            self.assertEqual(b"", result.stdout)
            return
        self.assertEqual(0, result.returncode)
        meta, payload = result.stdout.split(b"\n", 1)
        name, stream, length = meta.decode().split()
        self.assertEqual(len(payload), int(length))
        self.assertEqual("true", stream)
        body = json.loads(payload)
        self.assertEqual(MODEL, body.get("model") if name != "gemini" else body.get("model", MODEL))
        return name, body

    def test_four_protocols(self):
        for source in SAMPLES:
            for mode in SAMPLES:
                with self.subTest(source=source, mode=mode):
                    name, body = self.call(source, mode)
                    self.assertEqual(mode, name)
                    self.assertIn("请查询测试值", json.dumps(body, ensure_ascii=False))
                    self.assertIn("lookup", json.dumps(body["tools"]))

    def test_presets_and_account_boundary(self):
        for mode in ["deepseek", "openai", "magpie"]:
            for source in SAMPLES:
                with self.subTest(mode=mode, source=source):
                    name, body = self.call(source, mode)
                    native = mode == "magpie" or source == "responses" or mode == "deepseek" and source == "messages"
                    self.assertEqual(source if native else "chat", name)
        self.assertEqual("messages", self.call("messages", "deepseek-login")[0])
        self.call("responses", "deepseek-login", valid=False)
        self.call("chat", "deepseek-login", valid=False)

    def test_tool_round_trip(self):
        items = [*MESSAGES, {"type": "function_call", "name": "lookup", "arguments": '{"key":"local"}',
                              "call_id": "call_Douya"},
                 {"type": "function_call_output", "call_id": "call_Douya", "output": "synthetic_value"}]
        _, body = self.call("responses", "chat", {**SAMPLES["responses"], "input": items})
        self.assertEqual("call_Douya", body["messages"][-1]["tool_call_id"])
        self.assertEqual("synthetic_value", body["messages"][-1]["content"])
        self.assertEqual("lookup", body["messages"][-2]["tool_calls"][0]["function"]["name"])

    def test_deepseek_fields(self):
        data = {**SAMPLES["chat"], "max_completion_tokens": 123}
        _, body = self.call("chat", "deepseek", data)
        self.assertEqual(123, body["max_tokens"])
        self.assertNotIn("max_completion_tokens", body)
        _, adapted = self.call("responses", "deepseek", {**SAMPLES["responses"],
                               "stream_options": {"reasoning_summary_delivery": "test"}})
        self.assertNotIn("stream_options", adapted)
        _, chat = self.call("chat", "deepseek", {**SAMPLES["chat"],
                            "messages": [{"role": "developer", "content": "test"}, *MESSAGES]})
        self.assertEqual("system", chat["messages"][0]["role"])
        d = json.loads(json.dumps(SAMPLES["messages"]))
        d["tools"][0]["input_schema"]["properties"]["key"]["pattern"] = r"^[^\0]+$"
        _, body = self.call("messages", "deepseek-login", d)
        self.assertEqual(r"^[^\u0000]+$", body["tools"][0]["input_schema"]["properties"]["key"]["pattern"])

    def test_invalid_and_wrong_model(self):
        self.call("chat", "chat", version=2, valid=False)
        self.call("chat", "https://example.invalid", valid=False)
        for value in [{"model": MODEL, "models": []}, {"model": "wrong"}, [MODEL],
                      b'{"model":"wrong","model":"deepseek-flash"}', b"private-input", b'{"model":1}']:
            self.call("chat", "chat", value, valid=False)
        self.call("gemini", "chat", {"model": "wrong"}, valid=False)


if __name__ == "__main__":
    unittest.main()
