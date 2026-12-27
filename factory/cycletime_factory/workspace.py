"""Git storage for a run.

Agents never see a git directory. The repository is bare; a "worktree" is a plain export of a
commit, and what an agent changed is read back file by file and written with plumbing commands.
So hooks, filters, attributes and config in an agent-written tree are never honoured by the host.
"""
from __future__ import annotations

import hashlib
import os
import shutil
import stat
import subprocess
import threading
from pathlib import Path
from typing import Iterable

from .paths import owned, path_error
from .types import JoinResult, Part

MAX_FILE_BYTES = 5_000_000
MAX_TREE_FILES = 50_000
IGNORED_DIRS = {".git", "__pycache__", "node_modules", ".pytest_cache", ".cache", "target", ".mypy_cache"}
IGNORED_SUFFIXES = (".pyc", ".pyo", ".o", ".a", ".so", ".class", ".test", ".swp")

Tree = dict[str, tuple[str, str]]  # path -> (mode, blob sha)


class WorkspaceError(RuntimeError):
    pass


def safe_write(root: Path, rel: str, data: bytes, executable: bool = False) -> None:
    """Write a file under a directory the host just created, refusing to pass through symlinks."""
    error = path_error(rel)
    if error or rel.endswith("/"):
        raise WorkspaceError(f"bad file path {rel!r}: {error or 'is a directory'}")
    target = root
    for component in rel.split("/")[:-1]:
        target = target / component
        if target.is_symlink():
            raise WorkspaceError(f"symlink in path {rel!r}")
        target.mkdir(parents=True, exist_ok=True)
    target = target / rel.split("/")[-1]
    flags = os.O_WRONLY | os.O_CREAT | os.O_TRUNC | os.O_NOFOLLOW
    fd = os.open(target, flags, 0o755 if executable else 0o644)
    with os.fdopen(fd, "wb") as f:
        f.write(data)
    os.chmod(target, 0o755 if executable else 0o644)


def ignored(path: str) -> bool:
    """Build products and caches that are never committed."""
    return path.endswith(IGNORED_SUFFIXES) or any(c in IGNORED_DIRS for c in path.split("/")[:-1])


def scan_tree(root: Path) -> dict[str, tuple[str, bytes]]:
    """Regular files under an agent-written directory. Symlinks and special files are skipped."""
    found: dict[str, tuple[str, bytes]] = {}
    for directory, dirs, files in os.walk(root, followlinks=False):
        dirs[:] = [d for d in dirs if d not in IGNORED_DIRS]
        for name in files:
            full = Path(directory) / name
            rel = full.relative_to(root).as_posix()
            if path_error(rel) or ignored(rel):
                continue
            try:
                fd = os.open(full, os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK)
            except OSError:
                continue
            with os.fdopen(fd, "rb") as f:
                info = os.fstat(f.fileno())
                if not stat.S_ISREG(info.st_mode) or info.st_size > MAX_FILE_BYTES:
                    continue
                data = f.read(MAX_FILE_BYTES + 1)
            if data.startswith(b"\x7fELF"):
                continue
            found[rel] = ("100755" if info.st_mode & 0o111 else "100644", data)
            if len(found) > MAX_TREE_FILES:
                raise WorkspaceError(f"more than {MAX_TREE_FILES} files in {root}")
    return found


class Workspace:
    def __init__(self, root: Path):
        self.root = Path(root).resolve()
        self.git_dir = self.root / "repo.git"
        self.lock = threading.RLock()
        self._bases: dict[str, str] = {}
        self.base = ""      # the commit holding only the existing tree, before the scaffold

    # -- git plumbing -----------------------------------------------------
    def _git(self, *args: str, data: bytes | None = None, index: Path | None = None) -> bytes:
        env = {
            "PATH": os.environ.get("PATH", "/usr/bin:/bin"),
            "HOME": str(self.root),
            "GIT_CONFIG_GLOBAL": os.devnull,
            "GIT_CONFIG_NOSYSTEM": "1",
            "GIT_AUTHOR_NAME": "factory", "GIT_AUTHOR_EMAIL": "factory@localhost",
            "GIT_COMMITTER_NAME": "factory", "GIT_COMMITTER_EMAIL": "factory@localhost",
        }
        if index is not None:
            env["GIT_INDEX_FILE"] = str(index)
        cmd = ["git", f"--git-dir={self.git_dir}", "-c", f"core.hooksPath={os.devnull}",
               "-c", "core.quotePath=false", *args]
        proc = subprocess.run(cmd, input=data, env=env, capture_output=True)
        if proc.returncode != 0:
            raise WorkspaceError(f"git {args[0]} failed: {proc.stderr.decode(errors='replace').strip()}")
        return proc.stdout

    def tree(self, commit: str) -> Tree:
        out = self._git("ls-tree", "-r", "-z", "--full-tree", commit)
        result: Tree = {}
        for record in out.split(b"\0"):
            if not record:
                continue
            meta, name = record.split(b"\t", 1)
            mode, _, sha = meta.decode().split()
            result[name.decode()] = (mode, sha)
        return result

    def blob(self, sha: str) -> bytes:
        return self._git("cat-file", "blob", sha)

    def blobs(self, shas: list[str]) -> list[bytes]:
        """Many blobs with one git process."""
        out = self._git("cat-file", "--batch", data="".join(f"{s}\n" for s in shas).encode())
        result, at = [], 0
        for _ in shas:
            end = out.index(b"\n", at)
            size = int(out[at:end].split()[2])
            result.append(out[end + 1:end + 1 + size])
            at = end + 2 + size
        return result

    def _hash(self, data: bytes) -> str:
        sha = hashlib.sha1(b"blob %d\0" % len(data) + data).hexdigest()
        if not (self.git_dir / "objects" / sha[:2] / sha[2:]).exists():
            self._git("hash-object", "-w", "--no-filters", "--stdin", data=data)
        return sha

    def _commit(self, tree: Tree, parents: Iterable[str], message: str) -> str:
        index = self.root / f"index.{threading.get_ident()}"
        index.unlink(missing_ok=True)
        try:
            records = b"".join(f"{mode} {sha}\t{path}".encode() + b"\0" for path, (mode, sha) in sorted(tree.items()))
            self._git("update-index", "-z", "--index-info", data=records, index=index)
            tree_sha = self._git("write-tree", index=index).decode().strip()
        finally:
            index.unlink(missing_ok=True)
        args = ["commit-tree", tree_sha, "-m", message]
        for parent in parents:
            args += ["-p", parent]
        return self._git(*args).decode().strip()

    # -- public -----------------------------------------------------------
    def init(self, files: list[dict[str, str]], base: dict[str, tuple[str, bytes]] | None = None) -> str:
        """Commit the existing tree (`scan_tree`) as `base`, then `files` over it. Returns the latter."""
        with self.lock:
            self.root.mkdir(parents=True, exist_ok=True)
            self._git("init", "--quiet", "--bare", "--object-format=sha1")
            tree = {path: (mode, self._hash(data)) for path, (mode, data) in (base or {}).items()}
            self.base = self._commit(tree, [], "existing tree")
            tree.update({f["path"]: ("100755" if f["path"].endswith(".sh") else "100644",
                                     self._hash(f["text"].encode())) for f in files})
            sha = self._commit(tree, [self.base], "scaffold")
            self._git("update-ref", "refs/heads/main", sha)
            return sha

    def head(self) -> str:
        return self._git("rev-parse", "refs/heads/main").decode().strip()

    def export(self, commit: str, dest: Path) -> Path:
        """A fresh, clean checkout of `commit` in `dest` (which is replaced)."""
        with self.lock:
            tree = self.tree(commit)
            remove_tree(dest)
            dest.mkdir(parents=True)
            for (path, (mode, _)), data in zip(tree.items(), self.blobs([sha for _, sha in tree.values()])):
                safe_write(dest, path, data, mode == "100755")
        return dest

    def worktree(self, part_id: str, overlay: str = "") -> Path:
        """Own branch and directory for a part, from main, with its earlier work `overlay` on top."""
        with self.lock:
            base = self.head()
            tree = self.tree(base)
            if overlay:
                old_base = self._git("rev-parse", f"{overlay}^").decode().strip()
                before, after = self.tree(old_base), self.tree(overlay)
                for path in set(before) | set(after):
                    if before.get(path) != after.get(path):
                        if path in after:
                            tree[path] = after[path]
                        else:
                            tree.pop(path, None)
            start = self._commit(tree, [base], f"start {part_id}") if overlay else base
            self._git("update-ref", f"refs/heads/part/{part_id}", start)
            self._bases[part_id] = base
            return self.export(start, self.root / "worktrees" / part_id)

    def commit_owned(self, part: Part) -> tuple[str, list[str]]:
        """Commit the part's changes to owned files. Returns (commit, rejected paths)."""
        files = scan_tree(self.root / "worktrees" / part.id)
        with self.lock:
            base = self._bases[part.id]
            before = self.tree(base)
            tree = dict(before)
            rejected: list[str] = []
            for path, (mode, data) in files.items():
                sha = self._hash(data)
                if before.get(path) == (mode, sha):
                    continue
                if owned(path, part.owns):
                    tree[path] = (mode, sha)
                else:
                    rejected.append(path)
            for path in before:
                if path not in files and not ignored(path):
                    if owned(path, part.owns):
                        tree.pop(path, None)
                    else:
                        rejected.append(path)
            # a file cannot also be a directory
            for path in list(tree):
                if any(other.startswith(path + "/") for other in tree):
                    tree.pop(path)
                    rejected.append(path)
            commit = self._commit(tree, [base], f"part {part.id}")
            self._git("update-ref", f"refs/heads/part/{part.id}", commit)
            return commit, sorted(rejected)

    def join(self, part: Part) -> JoinResult:
        """Apply the part's commit to main. Ownership is disjoint, so a conflict means a bug."""
        with self.lock:
            commit = self._git("rev-parse", f"refs/heads/part/{part.id}").decode().strip()
            base = self._git("rev-parse", f"{commit}^").decode().strip()
            head = self.head()
            before, after, current = self.tree(base), self.tree(commit), self.tree(head)
            merged, conflicts = dict(current), []
            for path in sorted(set(before) | set(after)):
                if before.get(path) == after.get(path):
                    continue
                if current.get(path) not in (before.get(path), after.get(path)):
                    conflicts.append(path)
                elif path in after:
                    merged[path] = after[path]
                else:
                    merged.pop(path, None)
            if conflicts:
                return JoinResult(ok=False, commit=head, conflicts=conflicts)
            joined = self._commit(merged, [head, commit], f"join {part.id}")
            self._git("update-ref", "refs/heads/main", joined)
            return JoinResult(ok=True, commit=joined)

    def write_changes(self, start: str, end: str, dest: Path, exclude: tuple[str, ...] = ()) -> list[str]:
        """Apply what changed between two commits to an existing directory, leaving the rest alone."""
        before, after = self.tree(start), self.tree(end)
        skipped = []
        for path in sorted(set(before) | set(after)):
            if before.get(path) == after.get(path) or owned(path, exclude):
                continue
            try:
                if path in after:
                    mode, sha = after[path]
                    safe_write(dest, path, self.blob(sha), mode == "100755")
                elif not any((dest / p).is_symlink() for p in Path(path).parents):
                    (dest / path).unlink(missing_ok=True)
            except (OSError, WorkspaceError):
                skipped.append(path)
        return skipped

    def reset(self, commit: str) -> None:
        with self.lock:
            self._git("update-ref", "refs/heads/main", commit)


def remove_tree(path: Path) -> None:
    """Delete an agent-written tree, including directories it made unreadable. Never follows links."""
    if path.is_symlink() or path.is_file():
        path.unlink()
        return
    if not path.exists():
        return
    for directory, dirs, _ in os.walk(path, followlinks=False):
        for name in dirs:
            full = os.path.join(directory, name)
            if not os.path.islink(full):
                try:
                    os.chmod(full, 0o755)
                except OSError:
                    pass
    shutil.rmtree(path)
