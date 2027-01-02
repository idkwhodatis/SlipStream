#!/usr/bin/env python3
"""Checks what compiling won't catch: app/src components missing from the manifest (they crash only
when started) and app/ source directories nothing builds. Also checks links in the behaviour
checklist. Exits 1, listing problems."""

import argparse
import re
import subprocess
import sys
import tempfile
from pathlib import Path

ROOT = Path(__file__).resolve().parent
APP = ROOT / "app"
problems = []

built = set()
for script in (ROOT / "gradle").glob("*/build.gradle.kts"):
    built |= {d.split("/")[0] for d in re.findall(r'app\.resolve\("([^"]+)"\)', script.read_text())}
for d in sorted(APP.iterdir()):
    if d.is_dir() and d.name not in built and any(d.rglob("*.kt")):
        problems.append(f"app/{d.name} has Kotlin sources nothing builds")

declared = set(re.findall(r'<(?:activity|service|receiver|provider)\s[^>]*?android:name="[^"]*?\.?(\w+)"',
                          (APP / "AndroidManifest.xml").read_text(), re.S))
for source in sorted((APP / "src").rglob("*.kt")):
    for component in re.findall(r"^class (\w+)\s*:\s*\w*(?:Activity|Service|Receiver|Provider)\(",
                                source.read_text(), re.M):
        if component not in declared:
            problems.append(f"{component} (app/src) isn't in the manifest")

# The original checklist uses Kotlin test-class names. The fork also has
# Rust-only behavior, including tests in the exact CatPlay dependency revision.
# Validate those actual source files rather than marking them as manual or
# allowing any arbitrary URL to satisfy a checked item.
TEST_LABEL = r"(?:\w+Test|[\w -]+ tests)"
RUST_TEST = re.compile(r"(?m)^\s*#\[(?:\w+::)*test(?:\([^\n]*\))?\]")
CATPLAY_URL = "https://github.com/idkwhodatis/CatPlay"
CATPLAY_LINK = re.compile(rf"{re.escape(CATPLAY_URL)}/blob/([0-9a-f]{{40}})/([\w./-]+\.rs)")


def locked_catplay(repo):
    lock = (repo / "Cargo.lock").read_text()
    refs = set(re.findall(rf'git\+{re.escape(CATPLAY_URL)}\.git\?rev=([0-9a-f]{{40}})#([0-9a-f]{{40}})"', lock))
    if len(refs) == 1:
        rev, sha = next(iter(refs))
        if rev == sha:
            return sha
    return None


def git_output(repo, *args, timeout=30):
    return subprocess.run(
        ["git", "-C", str(repo), *args], check=True, text=True,
        stdout=subprocess.PIPE, stderr=subprocess.PIPE, timeout=timeout,
    ).stdout


def catplay_source(checkout, rev, path):
    # A caller-provided checkout is useful for offline validation. git show reads
    # the pinned object, not the current branch or uncommitted changes.
    if checkout is not None:
        return git_output(checkout, "show", f"{rev}:{path}")
    raise ValueError("no pinned CatPlay checkout")


def check_test_links(checklist, app, repo, catplay_checkout=None):
    text = checklist.read_text()
    links = dict(re.findall(rf"^\[({TEST_LABEL})\]: (\S+)$", text, re.M))
    kotlin_tests = {
        path.stem: path.resolve()
        for suite in ("unit-test", "android-test", "scenarios")
        for path in (app / suite).rglob("*Test.kt")
        if "@Test" in path.read_text()
    }
    errors = []
    checked = {}
    pin = locked_catplay(repo)
    # Fetch only once when the default CI invocation needs pinned external test
    # source; the repository and immutable revision are already a Cargo dependency.
    with tempfile.TemporaryDirectory(prefix="slipstream-check-catplay-") as temporary:
        checkout = catplay_checkout
        fetch_error = None

        def validate(label):
            nonlocal checkout, fetch_error
            target = links.get(label)
            if not target:
                return False
            if label.endswith("Test"):
                return kotlin_tests.get(label) == (checklist.parent / target).resolve()
            if target.startswith("https://"):
                match = CATPLAY_LINK.fullmatch(target)
                if not match or match[1] != pin or ".." in Path(match[2]).parts:
                    return False
                if checkout is None and fetch_error is None:
                    try:
                        git_output(temporary, "init", "--quiet")
                        git_output(temporary, "fetch", "--quiet", "--depth=1", "--no-tags",
                                   CATPLAY_URL + ".git", pin, timeout=90)
                        checkout = Path(temporary)
                    except (OSError, subprocess.SubprocessError):
                        fetch_error = "Couldn't fetch pinned CatPlay test sources"
                if checkout is None:
                    return False
                try:
                    return bool(RUST_TEST.search(catplay_source(checkout, pin, match[2])))
                except (OSError, ValueError, subprocess.SubprocessError):
                    return False
            path = (checklist.parent / target).resolve()
            if not path.is_relative_to(repo.resolve()) or path.suffix != ".rs" or not path.is_file():
                return False
            return bool(RUST_TEST.search(path.read_text()))

        for item in re.findall(r"^- \[x\] (.*(?:\n  .*)*)", text, re.M):
            names = re.findall(rf"\[({TEST_LABEL})\]", item)
            if not names:
                errors.append(f"No test linked for {item.splitlines()[0]}")
            for name in names:
                if name not in checked:
                    checked[name] = validate(name)
                if not checked[name]:
                    errors.append(f"Broken test link in {checklist.name}: {name}")
        if fetch_error:
            errors.append(fetch_error)
    return errors


parser = argparse.ArgumentParser(description=__doc__)
parser.add_argument("--catplay-checkout", type=Path,
                    help="Optional local CatPlay checkout containing the locked revision (no network fetch)")
args = parser.parse_args()
problems.extend(check_test_links(ROOT.parent / "docs/android-behaviour.md", APP, ROOT.parent,
                                 args.catplay_checkout))

for problem in problems:
    print(problem, file=sys.stderr)
sys.exit(1 if problems else 0)
