Design a program from the brief below. Several programmers will build it at the same time, each working on one part, unable to talk to each other. They only see the brief, your contracts and the scaffold. A separate tester, who sees only the brief and your contracts, writes black-box tests that run the program.

# Brief
$brief

# Where it is built and run
A Linux container with no network: $environment
No package can be installed, so use standard libraries only.

# What to return
- `title`: a short name.
- `image`: exactly `$image`.
- `buildCommand`: run from the program's root before testing, e.g. `make` or `true`. It must work without network.
- `runCommand`: a shell command that starts the program from ANY current directory. `$$ROOT` is the program's root, e.g. `python3 "$$ROOT/main.py"` or `"$$ROOT/bin/tool"`. Arguments are appended to it. It must not rely on the current directory.
- `contracts`: files under `contracts/`. They are all the programmers and the tester will share, so make them exact: every command and argument, every signature between parts, data formats, exact output text, exact error text and which stream it goes to, exit codes, and worked examples (command, input, output). Decide everything the brief leaves open. Never contradict the brief.
- `scaffold`: build files, the entry point, and anything more than one part needs (shared types, package markers). Complete files, not sketches. No part may write them later.
- `parts`: the pieces programmers build. Each has `id` (lower-case, like `parser`), `title`, `description` (what to build and which contract sections apply), `owns` (the exact files, or directories ending in `/`, that only this part writes; its own unit tests included), `deps` (ids of parts that must be finished first).

# Rules
- Choose as few parts as sensible. A small program is ONE part. Split only where the pieces are large enough and separable through a contract; at most $max_parts parts.
- Parts that can be built in parallel against the contracts have empty `deps`. Avoid chains.
- No file is owned by two parts. No part owns a scaffold file, anything under `contracts/` or anything under `tests/acceptance/`. A directory entry must not contain a scaffold file.
- Paths are relative, without `..`.
$errors
