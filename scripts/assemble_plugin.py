#!/usr/bin/env python3
"""Fills in the generated parts of the plugin: version, checksums and the recorded first answers.

    assemble_plugin.py --version 0.8.0 --out DIR [--bundle] [--program PATH] ASSET...

ASSET is a release file named cycletime-<version>-<platform>.gz or cycletime-<version>.jar.
DIR becomes a complete marketplace folder that `claude plugin install cycletime --marketplace DIR` accepts.
With --bundle the assets travel inside it, so nothing is downloaded. --out . updates this repository itself.
--program is a CycleTime that runs on this machine; its answers to the opening MCP messages are recorded.
"""
import argparse, hashlib, json, os, pathlib, re, shutil, subprocess, tempfile, threading

REPO = pathlib.Path(__file__).resolve().parent.parent


def record_answers(program, folder):
    """What the launcher replies while the program is still being fetched is what the program itself replies."""
    program = os.path.abspath(program)
    command = ["java", "-jar", program] if program.endswith(".jar") else [program]
    with tempfile.TemporaryDirectory() as home:
        env = {**os.environ, "CYCLETIME_HOME": home}
        env.pop("CYCLETIME_BINARY", None)
        bridge = subprocess.Popen(command + ["mcp"], stdin=subprocess.PIPE, stdout=subprocess.PIPE, text=True,
                                  bufsize=1, env=env, cwd=home)
        timer = threading.Timer(60, bridge.kill)
        timer.start()

        def ask(number, method, params):
            bridge.stdin.write(json.dumps({"jsonrpc": "2.0", "id": number, "method": method, "params": params}) + "\n")
            for line in bridge.stdout:
                reply = json.loads(line)
                if reply.get("id") == number:
                    if "result" not in reply:
                        raise SystemExit(f"{method} failed: {reply}")
                    return reply["result"]
            raise SystemExit(f"{command} mcp closed the connection during {method}")

        try:
            hello = ask(1, "initialize", {"protocolVersion": "2025-06-18", "capabilities": {},
                                          "clientInfo": {"name": "claude-code", "version": "2"}})
            bridge.stdin.write('{"jsonrpc":"2.0","method":"notifications/initialized"}\n')
            answers = {"initialize": hello}
            offered = [kind for kind in ("tools", "resources", "prompts") if kind in hello["capabilities"]]
            for number, kind in enumerate(offered, start=2):
                answers[f"{kind}_list"] = ask(number, f"{kind}/list", {})
        finally:
            timer.cancel()
            bridge.stdin.close()
            subprocess.run(command + ["stop"], env=env, cwd=home, stdout=subprocess.DEVNULL, timeout=30)
            bridge.wait(timeout=30)
    folder.mkdir(exist_ok=True)
    for name, result in answers.items():
        (folder / f"{name}.json").write_text(json.dumps(result, separators=(",", ":"), ensure_ascii=False) + "\n")


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--version", required=True)
    parser.add_argument("--out", required=True, type=pathlib.Path)
    parser.add_argument("--bundle", action="store_true")
    parser.add_argument("--program")
    parser.add_argument("assets", nargs="+", type=pathlib.Path)
    args = parser.parse_args()

    out = args.out.resolve()
    if out != REPO:
        if out.exists():
            raise SystemExit(f"{out} already exists")
        shutil.copytree(REPO / ".claude-plugin", out / ".claude-plugin")
        shutil.copytree(REPO / "plugin", out / "plugin")
    elif args.bundle:
        raise SystemExit("--bundle would put binaries into the repository")

    plugin = out / "plugin"
    manifest = plugin / ".claude-plugin" / "plugin.json"
    text, count = re.subn(r'("version": )"[^"]*"', rf'\1"{args.version}"', manifest.read_text(), count=1)
    if count != 1:
        raise SystemExit(f"no version in {manifest}")
    manifest.write_text(text)
    (plugin / "release" / "version").write_text(args.version + "\n")

    sums = []
    for asset in sorted(args.assets):
        if not re.fullmatch(rf"cycletime-{re.escape(args.version)}(-(macos|linux)-(arm64|x64)\.gz|\.jar)", asset.name):
            raise SystemExit(f"unexpected asset name for {args.version}: {asset.name}")
        sums.append(f"{hashlib.sha256(asset.read_bytes()).hexdigest()}  {asset.name}\n")
        if args.bundle:
            shutil.copy(asset, plugin / "release" / asset.name)
    (plugin / "release" / "checksums.txt").write_text("".join(sums))

    if args.program:
        record_answers(args.program, plugin / "mcp")
    print("".join(sums), end="")


main()
