"""Client and attacker for scripts/test-team-compose.sh.

probe HOST SECONDS TOKEN   once a second, GET /health and a signed-in tool call over https
hold HOST PORT COUNT SECONDS [plain]
                           keeps COUNT half-sent connections open, replacing those the server drops
office HOST SECONDS TOKEN [PEOPLE [ARRIVING]]
                           50 people behind one address, each with 7 open connections, at work;
                           person n signs in with TOKEN followed by n. Their sessions arrive
                           over ARRIVING seconds (30).
limit HOST LIMIT TOKEN     what a caller gets with more than LIMIT connections open, and far more
uploads HOST COUNT SECONDS TOKEN
                           opens as many signed-in requests whose body trickles in as it can, up to
                           COUNT at once, and renews those that end
slow HOST COUNT            anonymous request bodies larger than the proxy's buffer, sent slowly
                           to the billing webhook, which reads up to 1 MB from anyone
spoof HOST                 whether a caller can pass for another address with X-Forwarded-For
"""
import asyncio
import collections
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


async def read_answer(reader):
    head = (await reader.readuntil(b"\r\n\r\n")).decode().lower()
    status = int(head.split()[1])
    if "content-length:" in head:
        await reader.readexactly(int(head.split("content-length:")[1].split()[0]))
    elif "chunked" in head:
        while True:
            size = int((await reader.readline()).strip(), 16)
            await reader.readexactly(size + 2)
            if size == 0:
                break
    elif status not in (202, 204):
        await reader.read()
    return status, head


def connect(host, port=443):
    return asyncio.wait_for(asyncio.open_connection(host, port, ssl=CONTEXT, server_hostname=NAME), 10)


async def office(host, seconds, token, people=50, arriving=30.0):
    # A busy moment: each person's five agent sessions have a call under way at once, one connection
    # each, and the browser holds two.
    sessions, each = 5, 1
    browser = 2
    end = time.monotonic() + seconds
    counts = {"requests": 0, "open": 0, "most": 0}
    failures = collections.Counter()
    slowest = [0.0]
    times = []

    def post(person, session, method, params):
        body = json.dumps({"jsonrpc": "2.0", "id": 1, "method": method, "params": params})
        named = f"Mcp-Session-Id: {session}\r\n" if session else ""
        return (f"POST /mcp HTTP/1.1\r\nHost: {NAME}\r\nAuthorization: Bearer {token}{person}\r\n{named}"
                f"Accept: application/json\r\nContent-Type: application/json\r\n"
                f"X-CycleTime-Workspace: /work/proof{person}\r\nContent-Length: {len(body)}\r\n\r\n{body}").encode()

    async def connection(number, request):
        writer = None
        while time.monotonic() < end:
            started = time.monotonic()
            try:
                if writer is None:
                    reader, writer = await connect(host)
                    counts["open"] += 1
                    counts["most"] = max(counts["most"], counts["open"])
                writer.write(request)
                status, _ = await asyncio.wait_for(read_answer(reader), 10)
                if status != 200:
                    failures[status] += 1
                times.append(time.monotonic() - started)
                slowest[0] = max(slowest[0], times[-1])
                counts["requests"] += 1
                await asyncio.sleep(8)  # inside the proxy's 10 s keep-alive
            except (OSError, asyncio.TimeoutError, asyncio.IncompleteReadError) as error:
                failures[type(error).__name__] += 1
                counts["requests"] += 1
                if writer is not None:
                    writer.close()
                    counts["open"] -= 1
                    writer = None
                await asyncio.sleep(1)

    async def agent(person, number):
        total = people * sessions
        await asyncio.sleep((person * sessions + number) % total / total * arriving)
        hello = post(person, None, "initialize", {"protocolVersion": "2025-06-18", "capabilities": {},
                                                  "clientInfo": {"name": "proof", "version": "1"}})
        reader, writer = await connect(host)
        writer.write(hello)
        status, head = await asyncio.wait_for(read_answer(reader), 10)
        writer.close()
        session = head.split("mcp-session-id:")[1].split()[0] if "mcp-session-id:" in head else None
        if status != 200 or session is None:
            failures[f"initialize {status}"] += 1
            return
        work = post(person, session, "tools/call", {"name": "project_list_projects", "arguments": {}})
        ping = post(person, session, "ping", {})
        await asyncio.gather(*(connection(n, work if n == 0 else ping) for n in range(each)))

    health = f"GET /health HTTP/1.1\r\nHost: {NAME}\r\n\r\n".encode()

    async def tab(number):
        await asyncio.sleep(number / (people * browser) * 30)
        await connection(number, health)

    await asyncio.gather(
        *(agent(person, number) for person in range(1, people + 1) for number in range(sessions)),
        *(tab(n) for n in range(people * browser)))
    print(f"  office: {people} people, {counts['most']} connections open at once, "
          f"{counts['requests']} requests, {sum(failures.values())} failed, "
          f"95 % within {sorted(times)[int(len(times) * 0.95)] if times else 0:.2f}s, slowest {slowest[0]:.2f}s" +
          (f" {dict(failures)}" if failures else ""))
    sys.exit(0 if not failures and counts["most"] == people * (sessions * each + browser) else 1)


async def uploads(host, count, seconds, token):
    end = time.monotonic() + seconds
    head = (f"POST /mcp HTTP/1.1\r\nHost: {NAME}\r\nAuthorization: Bearer {token}\r\n"
            f"Content-Type: application/json\r\nContent-Length: 100000\r\n\r\n").encode()
    answers = collections.Counter()

    async def one():
        while time.monotonic() < end:
            writer = None
            try:
                reader, writer = await asyncio.wait_for(connect(host), 10)
                writer.write(head + b" " * 20000)  # more than the proxy keeps, so it goes to the server
                answer = asyncio.ensure_future(read_answer(reader))
                while not answer.done() and time.monotonic() < end:
                    await asyncio.wait({answer}, timeout=2)
                    writer.write(b" " * 100)
                if answer.done():
                    answers[answer.result()[0]] += 1
                else:
                    answer.cancel()
            except (OSError, asyncio.TimeoutError, asyncio.IncompleteReadError) as error:
                answers[type(error).__name__] += 1
            finally:
                if writer is not None:
                    writer.close()
            await asyncio.sleep(1)

    await asyncio.gather(*(one() for _ in range(count)))
    print(f"  the {count} slow uploads were told {dict(answers.most_common(4))}")


async def limit(host, allowed, token):
    held = []

    async def fill(up_to):
        while len(held) < up_to:
            batch = await asyncio.gather(*(connect(host) for _ in range(min(100, up_to - len(held)))),
                                         return_exceptions=True)
            held.extend(pair for pair in batch if not isinstance(pair, BaseException))
            if any(isinstance(pair, BaseException) for pair in batch):
                return

    async def ask_once():
        started = time.monotonic()
        try:
            answer = await asyncio.wait_for(ask(host, 443, tool(token, "project_list_projects", {})), 10)
        except (OSError, asyncio.TimeoutError) as error:
            answer = f"closed ({type(error).__name__})"
        return answer, time.monotonic() - started

    await fill(allowed + 5)
    over, took = await ask_once()
    print(f"  {len(held)} open: {over.splitlines()[0] if over else 'closed'} after {took:.2f}s: "
          f"{over.split(chr(13) + chr(10) * 1)[-1].strip()[:80]}")
    ok = over.startswith("HTTP/1.1 429") and "CYCLETIME_CONNECTIONS_PER_ADDRESS" in over and took < 3
    await fill(allowed + 200)
    far, took = await ask_once()
    print(f"  {len(held)} open: {far.splitlines()[0] if far else 'closed'} after {took:.2f}s")
    ok = ok and len(held) <= allowed + 100 and not far.startswith("HTTP/1.1 200") and took < 3
    sys.exit(0 if ok else 1)


async def slow(host, count):
    async def one():
        started = time.monotonic()
        try:
            reader, writer = await connect(host)
            writer.write(f"POST /billing/webhook HTTP/1.1\r\nHost: {NAME}\r\nContent-Type: application/json\r\n"
                         f"Stripe-Signature: t=1,v1={'0' * 64}\r\n"  # without one it is refused unread
                         f"Content-Length: 1000000\r\n\r\n".encode() + b" " * 40000)

            async def drip():
                while True:
                    await asyncio.sleep(1)
                    writer.write(b" " * 100)

            dripping = asyncio.create_task(drip())
            try:
                status, _ = await asyncio.wait_for(read_answer(reader), 30)
            finally:
                dripping.cancel()
                writer.close()
        except (OSError, asyncio.TimeoutError, asyncio.IncompleteReadError) as error:
            status = type(error).__name__
        return status, time.monotonic() - started

    results = await asyncio.gather(*(one() for _ in range(count)))
    statuses = sorted({str(status) for status, _ in results})
    print("  slow 1 MB bodies: " + ", ".join(
        f"{sum(str(s) == code for s, _ in results)} x {code}" for code in statuses) +
        f", longest held {max(took for _, took in results):.1f}s")
    sys.exit(0 if set(statuses) <= {"408", "429", "503"} and "408" in statuses
             and max(took for _, took in results) < 15 else 1)


async def spoof(host):
    statuses = []
    for number in range(40):
        request = (f"GET /sign-in/callback HTTP/1.1\r\nHost: {NAME}\r\nX-Forwarded-For: 10.1.{number}.1\r\n"
                   f"Forwarded: for=10.2.{number}.1\r\nConnection: close\r\n\r\n").encode()
        statuses.append((await asyncio.wait_for(ask(host, 443, request), 10)).split()[1])
    print(f"  40 sign-ins claiming 40 addresses: {statuses.count('429')} refused as one address")
    sys.exit(0 if "429" in statuses else 1)


if sys.argv[1] == "office":
    asyncio.run(office(sys.argv[2], float(sys.argv[3]), sys.argv[4], *map(int, sys.argv[5:6]),
                       *map(float, sys.argv[6:7])))
elif sys.argv[1] == "uploads":
    asyncio.run(uploads(sys.argv[2], int(sys.argv[3]), float(sys.argv[4]), sys.argv[5]))
elif sys.argv[1] == "limit":
    asyncio.run(limit(sys.argv[2], int(sys.argv[3]), sys.argv[4]))
elif sys.argv[1] == "slow":
    asyncio.run(slow(sys.argv[2], int(sys.argv[3])))
elif sys.argv[1] == "spoof":
    asyncio.run(spoof(sys.argv[2]))
elif sys.argv[1] == "probe":
    asyncio.run(probe(sys.argv[2], float(sys.argv[3]), sys.argv[4]))
else:
    asyncio.run(hold(sys.argv[2], int(sys.argv[3]), int(sys.argv[4]), float(sys.argv[5]), "plain" in sys.argv))
