"""Callers for scripts/test-team-memory.sh.

check HOST TOKEN                       one call of each kind, with the size of its answer
person HOST TOKEN                      asks for the projects every two seconds until stopped
read|stall HOST KIND COUNT TOKEN SECONDS
                                       COUNT callers at once, spread over eight accounts; KIND is page,
                                       get or next. "read" waits for every answer. "stall" never reads,
                                       and keeps the connections open for SECONDS.
Account n signs in with TOKEN followed by n, and with that as its web session for pages.
"""
import collections
import json
import socket
import ssl
import sys
import threading
import time

NAME = "tasks.example.com"
# The certificate is made for the test run and signed by nobody.
CONTEXT = ssl._create_unverified_context()
ACCOUNTS = 8
# The task with a megabyte of ampersands: the largest page there can be.
PAGE_TASK = "00000000-0000-4000-8000-000000010002"


def connect(host, receive_buffer=None, timeout=60):
    plain = socket.socket()
    if receive_buffer:
        plain.setsockopt(socket.SOL_SOCKET, socket.SO_RCVBUF, receive_buffer)
    plain.settimeout(timeout)
    plain.connect((host, 443))
    return CONTEXT.wrap_socket(plain, server_hostname=NAME)


def ask(host, request, timeout=60):
    with connect(host, timeout=timeout) as connection:
        connection.sendall(request)
        parts = []
        while part := connection.recv(65536):
            parts.append(part)
    return b"".join(parts)


def get(path, header):
    return ("GET %s HTTP/1.1\r\nHost: %s\r\n%s\r\nConnection: close\r\n\r\n" % (path, NAME, header)).encode()


def tool(token, name, arguments):
    body = json.dumps({"jsonrpc": "2.0", "id": 1, "method": "tools/call",
                       "params": {"name": name, "arguments": arguments}})
    return ("POST /mcp HTTP/1.1\r\nHost: %s\r\nAuthorization: Bearer %s\r\nContent-Type: application/json\r\n"
            "Accept: application/json\r\nConnection: close\r\nContent-Length: %d\r\n\r\n%s"
            % (NAME, token, len(body), body)).encode()


def request(kind, token):
    if kind == "page":
        return get("/dashboard/issues/" + PAGE_TASK, "Cookie: __Host-ct_session=" + token)
    if kind == "get":
        return tool(token, "issue_get_issue", {"id": "TEN-10001"})
    return tool(token, "session_get_next_task", {"project": "TEN"})


def status(answer):
    if not answer:
        return "nothing"
    return answer[9:12].decode() + (" tool error" if b'"isError":true' in answer else "")


def check(host, token):
    for kind in ("page", "get", "next"):
        answer = ask(host, request(kind, token + "1"))
        print("  %-4s %s, %d bytes" % (kind, status(answer), len(answer)))
        assert status(answer) == "200", answer[:500]


def person(host, token):
    while True:
        started = time.time()
        try:
            got = status(ask(host, get("/api/v1/projects", "Authorization: Bearer " + token), timeout=40))
        except OSError as error:
            got = type(error).__name__
        print("%s %.2f" % (got, time.time() - started), flush=True)
        time.sleep(2)


def read(host, kind, count, token, seconds):
    answers = []

    def one(account):
        try:
            answers.append(status(ask(host, request(kind, token + str(account)), timeout=seconds)))
        except OSError as error:
            answers.append(type(error).__name__)

    callers = [threading.Thread(target=one, args=(i % ACCOUNTS + 1,), daemon=True) for i in range(count)]
    for caller in callers:
        caller.start()
    end = time.time() + seconds
    for caller in callers:
        caller.join(max(0, end - time.time()))
    print("  callers: %s, %d still waiting" % (dict(collections.Counter(answers)), count - len(answers)))


def stall(host, kind, count, token, seconds):
    held, failed = [], []

    def one(account):
        try:
            connection = connect(host, receive_buffer=4096)
            held.append(connection)
            connection.sendall(request(kind, token + str(account)))
        except OSError as error:
            failed.append(type(error).__name__)

    for i in range(count):
        threading.Thread(target=one, args=(i % ACCOUNTS + 1,), daemon=True).start()
        time.sleep(0.01)
    time.sleep(seconds)
    print("  callers: %d holding a connection without reading, %s" % (len(held), dict(collections.Counter(failed))))


if __name__ == "__main__":
    threading.stack_size(256 * 1024)
    mode, host = sys.argv[1], sys.argv[2]
    if mode == "check":
        check(host, sys.argv[3])
    elif mode == "person":
        person(host, sys.argv[3])
    else:
        {"read": read, "stall": stall}[mode](host, sys.argv[3], int(sys.argv[4]), sys.argv[5], int(sys.argv[6]))
