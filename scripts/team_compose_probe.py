"""Client and attacker for scripts/test-team-compose.sh.

probe HOST SECONDS TOKEN   once a second, GET /health and a signed-in tool call over https
hold HOST PORT COUNT SECONDS [plain]
                           keeps COUNT half-sent connections open, replacing those the server drops
"""
import asyncio
import json
import ssl
import sys
import time

NAME = "tasks.example.com"
# The certificate is made for the test run and signed by nobody.
CONTEXT = ssl._create_unverified_context()


async def ask(host, port, request):
    reader, writer = await asyncio.open_connection(host, port, ssl=CONTEXT, server_hostname=NAME)
    try:
        writer.write(request)
        return (await reader.read()).decode()
    finally:
        writer.close()


def tool(token, name, arguments):
    body = json.dumps({"jsonrpc": "2.0", "id": 1, "method": "tools/call",
                       "params": {"name": name, "arguments": arguments}})
    return (f"POST /mcp HTTP/1.1\r\nHost: {NAME}\r\nAuthorization: Bearer {token}\r\n"
            f"Accept: application/json\r\nContent-Type: application/json\r\n"
            f"X-CycleTime-Workspace: /work/proof\r\nContent-Length: {len(body)}\r\n"
            f"Connection: close\r\n\r\n{body}").encode()


async def once(host, request, expected):
    started = time.monotonic()
    try:
        answer = await asyncio.wait_for(ask(host, 443, request), 10)
        ok = answer.startswith("HTTP/1.1 200") and expected in answer and '"isError":true' not in answer
    except (OSError, asyncio.TimeoutError):
        ok = False
    return ok, time.monotonic() - started


async def probe(host, seconds, token):
    health = f"GET /health HTTP/1.1\r\nHost: {NAME}\r\nConnection: close\r\n\r\n".encode()
    listing = tool(token, "project_list_projects", {})
    results = []
    end = time.monotonic() + seconds
    while True:
        results.append((await once(host, health, "healthy"), await once(host, listing, "PROOF")))
        if time.monotonic() >= end:
            break
        await asyncio.sleep(1)
    for name, column in (("health", 0), ("tool call", 1)):
        good = sum(pair[column][0] for pair in results)
        slowest = max(pair[column][1] for pair in results)
        print(f"  {name}: {good} of {len(results)} answered, slowest {slowest:.2f}s")
    sys.exit(0 if all(a[0] and b[0] for a, b in results) else 1)


async def hold(host, port, count, seconds, plain):
    end = time.monotonic() + seconds
    opened = [0, 0]  # now, most at once

    async def one(number):
        while time.monotonic() < end:
            try:
                secure = not plain and number % 2 == 0
                reader, writer = await asyncio.wait_for(asyncio.open_connection(
                    host, port, ssl=CONTEXT if secure else None,
                    server_hostname=NAME if secure else None), 10)
                writer.write(b"GET /health HTTP/1.1\r\nHost: x\r\nX-Slow: ")
                opened[0] += 1
                opened[1] = max(opened)
                try:
                    await asyncio.wait_for(reader.read(), max(0.1, end - time.monotonic()))
                finally:
                    opened[0] -= 1
                    writer.close()
            except (OSError, asyncio.TimeoutError):
                pass
            await asyncio.sleep(0.5)

    await asyncio.gather(*(one(number) for number in range(count)))
    print(f"  attacker: {count} connections wanted, at most {opened[1]} open at once")


if sys.argv[1] == "probe":
    asyncio.run(probe(sys.argv[2], float(sys.argv[3]), sys.argv[4]))
else:
    asyncio.run(hold(sys.argv[2], int(sys.argv[3]), int(sys.argv[4]), float(sys.argv[5]), "plain" in sys.argv))
