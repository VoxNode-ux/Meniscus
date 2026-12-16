#!/usr/bin/env python3
"""
summarize_ci.py - summarize GitHub Actions ymls and audit a Gradle/Android repo.

  1. Summary of every .github/workflows/*.yml (triggers, jobs, steps, secrets)
  2. Zero-dependency check (gradle deps, main-source imports, manifest permissions)
  3. Build-compatibility check (AGP version vs the Gradle version pinned in CI + wrapper)
  4. Workflow/repo hardening (permissions, pipefail, secrets, .gitignore, dependabot)

Usage:  python3 summarize_ci.py [repo_root]        (needs PyYAML: pip install pyyaml)
Exit code: 0 = no problems, 1 = at least one FAIL.
"""
import re
import sys
from pathlib import Path

import yaml

ROOT = Path(sys.argv[1] if len(sys.argv) > 1 else ".").resolve()
FAILS: list[str] = []
WARNS: list[str] = []

# Minimum Gradle per AGP minor, from developer.android.com release notes. Extend as needed.
AGP_MIN_GRADLE = {"9.0": "9.1.0", "9.1": "9.3.1", "9.2": "9.4.1", "9.3": "9.5.0", "9.5": "9.6.0", "9.6": "9.7.1"}


def vkey(v: str):
    return tuple(int(x) for x in re.findall(r"\d+", v))


def fail(msg): FAILS.append(msg); print(f"  [FAIL] {msg}")
def warn(msg): WARNS.append(msg); print(f"  [WARN] {msg}")
def ok(msg): print(f"  [ OK ] {msg}")
def head(t): print(f"\n{'=' * 78}\n{t}\n{'=' * 78}")


# ------------------------------------------------------------------ 1. workflow summary
def triggers(doc: dict) -> str:
    on = doc.get("on", doc.get(True))          # PyYAML parses the bare key `on:` as boolean True
    if isinstance(on, str): return on
    if isinstance(on, list): return ", ".join(on)
    out = []
    for k, v in (on or {}).items():
        extra = ""
        if isinstance(v, dict):
            extra = " " + "; ".join(f"{a}={b}" for a, b in v.items())
        out.append(k + extra)
    return ", ".join(out)


def summarize_workflows() -> dict:
    head("1. WORKFLOW SUMMARY")
    gradle_versions = {}
    files = sorted((ROOT / ".github" / "workflows").glob("*.y*ml"))
    if not files:
        warn("no workflow files found")
    for f in files:
        doc = yaml.safe_load(f.read_text())
        print(f"\n{f.relative_to(ROOT)}  ->  \"{doc.get('name', f.stem)}\"")
        print(f"  triggers    : {triggers(doc)}")
        if "permissions" in doc: print(f"  permissions : {doc['permissions']}")
        if "concurrency" in doc: print(f"  concurrency : {doc['concurrency']}")
        for jid, job in doc.get("jobs", {}).items():
            steps = job.get("steps", [])
            print(f"  job '{jid}': runs-on={job.get('runs-on')}, timeout={job.get('timeout-minutes', 'default')} min, {len(steps)} steps")
            for i, s in enumerate(steps, 1):
                label = s.get("name") or s.get("uses") or (s.get("run", "").strip().splitlines() or ["?"])[0]
                kind = f"uses {s['uses']}" if "uses" in s else "run"
                print(f"    {i:>2}. {label}  [{kind}]")
                w = s.get("with") or {}
                if "gradle-version" in w:
                    gradle_versions[f"{f.name}"] = str(w["gradle-version"])
                if "java-version" in w:
                    print(f"        java {w['java-version']} ({w.get('distribution', '?')})")
            used = sorted(set(re.findall(r"secrets\.(\w+)", f.read_text())))
            if used: print(f"  secret names referenced: {', '.join(used)}")
    return gradle_versions


# ------------------------------------------------------------------ 2. zero-dependency audit
def audit_zero_dependency():
    head("2. ZERO-DEPENDENCY CHECK")
    gradle = (ROOT / "app" / "build.gradle.kts")
    if not gradle.exists():
        warn("app/build.gradle.kts not found"); return
    text = gradle.read_text()

    runtime, test = [], []
    for line in text.splitlines():
        s = line.split("//")[0].strip()
        m = re.match(r"(implementation|api|runtimeOnly|compileOnly|testImplementation|testRuntimeOnly|androidTestImplementation)\((.*)\)", s)
        if m:
            (runtime if m.group(1) in ("implementation", "api", "runtimeOnly", "compileOnly") else test).append(f"{m.group(1)}({m.group(2)})")
    print(f"  runtime deps declared: {len(runtime)}   test-only deps declared: {len(test)}")
    for t in test: print(f"     test: {t}")
    ok("no runtime dependencies in app/build.gradle.kts") if not runtime else fail(f"runtime deps: {runtime}")

    # imports in production code must be platform (android/java/javax) or kotlin only
    allowed = re.compile(r"^(android|java|javax|kotlin|dev\.meniscus)\b")
    bad = {}
    for kt in (ROOT / "app/src/main").rglob("*.kt"):
        for ln, line in enumerate(kt.read_text().splitlines(), 1):
            m = re.match(r"import\s+([\w.]+)", line)
            if m and not allowed.match(m.group(1)):
                bad.setdefault(m.group(1), []).append(f"{kt.name}:{ln}")
    if bad: fail(f"third-party imports in main sources: {bad}")
    else: ok("every import in src/main is android.* / java.* / kotlin.* / own package")

    # androidx is a third-party library even though Google ships it
    ax = [str(p.relative_to(ROOT)) for p in (ROOT / "app/src/main").rglob("*") if p.is_file() and "androidx" in p.read_text(errors="ignore")]
    ok("no androidx references in src/main") if not ax else fail(f"androidx used in: {ax}")

    # manifest: no network permissions
    mf = ROOT / "app/src/main/AndroidManifest.xml"
    perms = set(re.findall(r'uses-permission[^>]*android:name="([^"]+)"', mf.read_text()))
    net = {p for p in perms if re.search(r"INTERNET|NETWORK_STATE|WIFI_STATE", p)}
    print(f"  manifest permissions: {sorted(perms)}")
    ok("no network permissions") if not net else fail(f"network permissions: {net}")

    # the implicit one: Kotlin stdlib (allowed by CI, shrunk by R8)
    warn("kotlin-stdlib is still added implicitly by the Kotlin plugin; CI allows it, so 'zero' here means zero THIRD-PARTY")


# ------------------------------------------------------------------ 3. why the build fails
def check_compat(ci_gradle: dict):
    head("3. BUILD COMPATIBILITY (why CI fails)")
    top = (ROOT / "build.gradle.kts").read_text()
    m = re.search(r'com\.android\.application"\)\s*version\s*"([\d.]+)"', top)
    if not m:
        warn("could not read AGP version from build.gradle.kts"); return
    agp = m.group(1)
    minor = ".".join(agp.split(".")[:2])
    need = AGP_MIN_GRADLE.get(minor)
    print(f"  AGP version      : {agp}")
    print(f"  AGP needs Gradle : >= {need or 'unknown (not in table)'}")
    if not need:
        warn(f"AGP {minor} is not in AGP_MIN_GRADLE: Gradle compatibility NOT verified, check developer.android.com/build/releases/about-agp")

    pinned = dict(ci_gradle)
    wp = ROOT / "gradle/wrapper/gradle-wrapper.properties"
    if wp.exists():
        wm = re.search(r"gradle-([\d.]+)-(?:bin|all)\.zip", wp.read_text())
        if wm: pinned["gradle-wrapper.properties"] = wm.group(1)
    for where, ver in pinned.items():
        print(f"  pinned in {where:<28}: {ver}")
        if need and vkey(ver) < vkey(need):
            fail(f"{where} pins Gradle {ver} but AGP {agp} requires >= {need}  -> build stops at configuration time")
        elif need:
            ok(f"{where}: Gradle {ver} satisfies AGP {agp}")

    gp = (ROOT / "gradle.properties").read_text() if (ROOT / "gradle.properties").exists() else ""
    ax_false = re.search(r"android\.useAndroidX\s*=\s*false", gp)
    gradle_txt = (ROOT / "app/build.gradle.kts").read_text()
    if ax_false and re.search(r'androidTestImplementation\("androidx\.', gradle_txt):
        warn("android.useAndroidX=false but androidTestImplementation uses androidx.test: "
             "the emulator workflow (connectedDebugAndroidTest) may be rejected - verify against the real log")


# ------------------------------------------------------------------ 4. workflow / repo hardening
def audit_hardening():
    head("4. WORKFLOW + REPO HARDENING")
    wf_dir = ROOT / ".github" / "workflows"
    for f in sorted(wf_dir.glob("*.y*ml")):
        text = f.read_text()
        doc = yaml.safe_load(text)
        n = f.name
        if "permissions" not in doc:
            fail(f"{n}: no top-level `permissions:` (token defaults can be write) -> add `permissions: contents: read`")
        else:
            ok(f"{n}: permissions declared")
        shell = ((doc.get("defaults") or {}).get("run") or {}).get("shell")
        pipes = re.search(r"\|\s*tee\b", text)
        if pipes and shell != "bash":
            fail(f"{n}: uses `| tee` without `defaults.run.shell: bash` (no pipefail): a failing command is hidden and the check passes")
        # secrets pasted straight into a run: script (shell-visible / injectable)
        for job in doc.get("jobs", {}).values():
            for st in job.get("steps", []):
                if "${{ secrets." in st.get("run", ""):
                    fail(f"{n}: secret interpolated directly in a `run:` script; pass it through `env:` instead")
    movable = sorted({f"{a}@{b}" for f in wf_dir.glob("*.y*ml")
                      for a, b in re.findall(r"uses:\s*([\w./-]+)@(\S+)", f.read_text())
                      if not re.fullmatch(r"[0-9a-f]{40}", b)})
    warn(f"{len(movable)} actions use movable tags instead of commit SHAs ({', '.join(movable)}): run the Pin helper workflow / pinhelper.py") if movable else ok("every action is pinned to a commit SHA")
    ok(".gitignore present") if (ROOT / ".gitignore").exists() else fail("no .gitignore: keystores / local.properties / build output can be committed by accident")
    ok("dependabot.yml present") if (ROOT / ".github/dependabot.yml").exists() else warn("no .github/dependabot.yml: action/Gradle versions will go stale")
    ok("gradle/verification-metadata.xml present") if (ROOT / "gradle/verification-metadata.xml").exists() else warn("no gradle/verification-metadata.xml: Maven dependency checksums are not enforced")
    wp = ROOT / "gradle/wrapper/gradle-wrapper.properties"
    if wp.exists() and "distributionSha256Sum=" not in wp.read_text(): warn("gradle-wrapper.properties has no distributionSha256Sum")
    tracked = [str(p.relative_to(ROOT)) for ext in ("*.jks", "*.keystore", "*.p12") for p in ROOT.rglob(ext)]
    ok("no keystore files in the repo") if not tracked else fail(f"signing material in repo: {tracked}")
    rel = (ROOT / "app/build.gradle.kts").read_text()
    if 'getByName("debug")' in rel:
        warn("release build falls back to the DEBUG key when no keystore env is set; fine locally, never publish such an APK (release.yml now fails closed)")


def main():
    ci = summarize_workflows()
    audit_zero_dependency()
    check_compat(ci)
    audit_hardening()
    head("RESULT")
    print(f"  {len(FAILS)} fail, {len(WARNS)} warn")
    sys.exit(1 if FAILS else 0)


if __name__ == "__main__":
    main()
