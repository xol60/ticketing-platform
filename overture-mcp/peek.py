"""Starts server.py the way Claude Code does, and prints the raw messages.

    uv run peek.py                                   what does the server offer?
    uv run peek.py find_events '{"city": "hanoi"}'   call one tool
    uv run peek.py prompts/get '{"name": "..."}'     send any other method

Uses no MCP library on purpose: each message is one line of JSON.
"""

import json
import subprocess
import sys
from pathlib import Path

SERVER = Path(__file__).with_name("server.py")
META = {
    "io.modelcontextprotocol/protocolVersion": "2026-07-28",
    "io.modelcontextprotocol/clientCapabilities": {},
}


def ask(server: subprocess.Popen, request_id: int, method: str, **params) -> None:
    request = {
        "jsonrpc": "2.0",
        "id": request_id,
        "method": method,
        "params": {**params, "_meta": META},
    }
    print(f"\n>>> {method}\n{json.dumps(request, indent=2, ensure_ascii=False)}")
    server.stdin.write(json.dumps(request) + "\n")
    server.stdin.flush()

    answer = json.loads(server.stdout.readline())
    print(f"<<< answer\n{json.dumps(answer, indent=2, ensure_ascii=False)}")


with subprocess.Popen(
    [sys.executable, str(SERVER)],
    stdin=subprocess.PIPE,
    stdout=subprocess.PIPE,
    text=True,
) as server:
    if len(sys.argv) > 1:
        arguments = json.loads(sys.argv[2]) if len(sys.argv) > 2 else {}
        if "/" in sys.argv[1]:
            ask(server, 1, sys.argv[1], **arguments)
        else:
            ask(server, 1, "tools/call", name=sys.argv[1], arguments=arguments)
    else:
        ask(server, 1, "server/discover")
        ask(server, 2, "tools/list")
        ask(server, 3, "resources/list")
        ask(server, 4, "prompts/list")
    server.stdin.close()
