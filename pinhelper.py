#!/usr/bin/env python3
"""
pinhelper.py - pin everything that can be pinned (stdlib only, needs network + a GitHub token).

  1. every `uses: owner/repo@tag` in .github/workflows/*.yml  ->  `uses: owner/repo@<40-char commit SHA> # vX.Y.Z`
  2. gradle/wrapper/gradle-wrapper.properties                 ->  adds distributionSha256Sum=<sha256 published by gradle.org>

Modes:
  python3 pinhelper.py                 dry run: print what would change
  python3 pinhelper.py --write         edit the files in place
  python3 pinhelper.py --check         exit 1 if anything is still unpinned (use in CI)
  --report FILE                        also write a markdown report

Auth: set GITHUB_TOKEN (GitHub Actions provides one). Without it the API allows only 60 requests/hour.
Already-pinned actions are left alone; Dependabot (github-actions ecosystem) keeps SHA pins fresh and
updates the `# vX.Y.Z` comment.
"""
import argparse
import json
import os
import re
import sys
import urllib.error
import urllib.request
from pathlib import Path

SHA_RE = re.compile(r"[0-9a-f]{40}")
USES_RE = re.compile(r"^(?P<pre>[ \t]*(?:-[ \t]+)?uses:[ \t]*)(?P<action>[^\s@#]+)@(?P<ref>[^\s#]+)(?P<tail>[ \t]*#.*)?$", re.M)


class GitHub:
    """Thin GitHub REST client. Tests replace `get` with a fake."""

    def __init__(self, token: str | None):
        self.token = token

    def get(self, path: str):
        req = urllib.request.Request("https://api.github.com" + path, headers={
            "Accept": "application/vnd.github+json",
            "X-GitHub-Api-Version": "2022-11-28",
            "User-Agent": "pinhelper",
            **({"Authorization": f"Bearer {self.token}"} if self.token else {}),
        })
        try:
            with urllib.request.urlopen(req, timeout=30) as r:
                return json.load(r)
        except urllib.error.HTTPError as e:
            if e.code == 404:
                return None
            raise


def deref_to_commit(gh, owner, repo, obj) -> str:
    """Follow annotated tags until we reach the commit SHA (a tag object's SHA is NOT the commit)."""
    for _ in range(5):
        if obj["type"] != "tag":
            return obj["sha"]
        tag = gh.get(f"/repos/{owner}/{repo}/git/tags/{obj['sha']}")
        if tag is None:
            raise RuntimeError(f"cannot read tag object {obj['sha']} in {owner}/{repo}")
        obj = tag["object"]
    raise RuntimeError("tag chain too deep")


def matching(gh, owner, repo, kind, prefix):
    return gh.get(f"/repos/{owner}/{repo}/git/matching-refs/{kind}/{prefix}?per_page=100") or []


def vkey(tag: str):
    return tuple(int(x) for x in re.findall(r"\d+", tag))


def resolve(gh, owner, repo, ref):
    """-> (commit_sha, human_label). Label is the most specific stable version at that commit (v7 -> v7.0.0)."""
    for kind in ("tags", "heads"):
        exact = [r for r in matching(gh, owner, repo, kind, ref) if r["ref"] == f"refs/{kind}/{ref}"]
        if not exact:
            continue
        sha = deref_to_commit(gh, owner, repo, exact[0]["object"])
        label = ref
        if kind == "tags":
            best = None
            pat = re.compile(rf"^refs/tags/{re.escape(ref)}(\.\d+)+$")      # v7 -> v7.0.0, v7.1.2 (no prereleases)
            for r in matching(gh, owner, repo, "tags", ref + "."):
                if pat.match(r["ref"]) and deref_to_commit(gh, owner, repo, r["object"]) == sha:
                    name = r["ref"].removeprefix("refs/tags/")
                    if best is None or vkey(name) > vkey(best):
                        best = name
            label = best or ref
        return sha, label
    raise LookupError(f"{owner}/{repo}@{ref}: no such tag or branch")


def pin_workflows(root: Path, gh, write: bool, rows: list):
    """Returns the number of still-unpinned actions after this run (0 when --write succeeded)."""
    cache, remaining = {}, 0
    for f in sorted((root / ".github" / "workflows").glob("*.y*ml")):
        text = f.read_text()

        def sub(m):
            nonlocal remaining
            action, ref = m["action"], m["ref"]
            if action.startswith(("./", "docker://")):
                return m[0]
            if SHA_RE.fullmatch(ref):
                rows.append((f.name, action, ref[:12], "already pinned"))
                return m[0]
            owner, repo = action.split("/")[:2]
            key = (owner, repo, ref)
            try:
                if key not in cache:
                    cache[key] = resolve(gh, owner, repo, ref)
                sha, label = cache[key]
            except Exception as e:                                         # keep going, report at the end
                rows.append((f.name, action, ref, f"ERROR: {e}"))
                remaining += 1
                return m[0]
            rows.append((f.name, action, f"{ref} -> {sha[:12]}", f"# {label}"))
            if not write:
                remaining += 1
                return m[0]
            return f"{m['pre']}{action}@{sha} # {label}"

        new = USES_RE.sub(sub, text)
        if write and new != text:
            f.write_text(new)
    return remaining


def pin_gradle_distribution(root: Path, fetch, write: bool, rows: list) -> int:
    p = root / "gradle" / "wrapper" / "gradle-wrapper.properties"
    if not p.exists():
        rows.append(("gradle-wrapper.properties", "-", "-", "not found, skipped"))
        return 0
    text = p.read_text()
    m = re.search(r"^distributionUrl=(.+)$", text, re.M)
    if not m:
        rows.append((p.name, "-", "-", "no distributionUrl"))
        return 1
    url = m[1].replace("\\:", ":")
    if not url.startswith("https://services.gradle.org/"):
        rows.append((p.name, url, "-", "custom host: not touched"))
        return 0
    digest = fetch(url + ".sha256").strip().split()[0].lower()
    if not re.fullmatch(r"[0-9a-f]{64}", digest):
        rows.append((p.name, url, "-", f"ERROR: bad checksum response {digest[:40]!r}"))
        return 1
    cur = re.search(r"^distributionSha256Sum=(.*)$", text, re.M)
    if cur and cur[1].strip() == digest:
        rows.append((p.name, url.rsplit("/", 1)[-1], digest[:12], "already pinned"))
        return 0
    rows.append((p.name, url.rsplit("/", 1)[-1], digest[:12], "distributionSha256Sum"))
    if not write:
        return 1
    new = re.sub(r"^distributionSha256Sum=.*\n?", "", text, flags=re.M)
    new = re.sub(r"^(distributionUrl=.*)$", rf"\1\ndistributionSha256Sum={digest}", new, count=1, flags=re.M)
    p.write_text(new)
    return 0


def http_text(url: str) -> str:
    with urllib.request.urlopen(urllib.request.Request(url, headers={"User-Agent": "pinhelper"}), timeout=60) as r:
        return r.read().decode()


def main(argv=None, gh=None, fetch=http_text):
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--root", default=".")
    ap.add_argument("--write", action="store_true", help="edit files in place")
    ap.add_argument("--check", action="store_true", help="exit 1 if anything is unpinned; never writes")
    ap.add_argument("--report", help="write a markdown report to this file")
    a = ap.parse_args(argv)
    root, write = Path(a.root).resolve(), a.write and not a.check
    gh = gh or GitHub(os.environ.get("GITHUB_TOKEN"))

    rows: list = []
    left = pin_workflows(root, gh, write, rows) + pin_gradle_distribution(root, fetch, write, rows)

    lines = ["| file | target | detail | result |", "|---|---|---|---|"] + [f"| {' | '.join(map(str, r))} |" for r in rows]
    out = "\n".join(lines)
    print(out)
    if a.report:
        Path(a.report).write_text("## pinhelper report\n\n" + out + "\n")
    errors = [r for r in rows if "ERROR" in str(r[3])]
    print(f"\n{'written' if write else 'dry-run'}: {len(rows)} entries, {left} still unpinned, {len(errors)} errors")
    return 1 if (errors or (a.check and left) ) else 0


if __name__ == "__main__":
    sys.exit(main())
