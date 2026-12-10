#!/usr/bin/env python3
"""Bring the CreteOS build of this client up to upstream, build it and (optionally) install it.

This repository is a CreteOS fork. Its own changes live on the `crete` branch, kept small and
isolated so upstream merges stay clean. Never update the installed CreteOS build through the app's
own updater: that installs the official package beside it. Update it with this script instead:

    python3 tools/crete/update-from-upstream.py                 # merge + build
    python3 tools/crete/update-from-upstream.py --install SERIAL # ... then adb install over the device copy
    python3 tools/crete/update-from-upstream.py --push           # ... then push crete to the fork

Steps: check the tree is clean, fast-forward `crete` from the fork, fetch upstream, merge it with a
merge commit (history stays readable, pushes never need --force), build the CreteOS variant, print
the APK's SHA-256 and signer, and install only if the device copy has the same signer.

Signing: the CreteOS variant is signed with the building machine's default Android debug key
(~/.android/debug.keystore). CreteOS itself must use the same key (Moonlight V+ needs CreteOS's
signature permission). If the device copy was signed by another machine's key, `adb install -r`
fails; reinstalling means uninstalling first, which loses the app's pairing and sign-in. Ask first.

On a conflict the script stops and lists the files. Resolve by keeping both sides: upstream's new
behaviour plus the crete additions (launch settings, CreteOS host address, stream reports, own package,
neutral look). The crete build type lives in app/crete.gradle and app/src/crete; keep it there.
"""
import argparse
import hashlib
import os
import platform
import shutil
import subprocess
import sys
from pathlib import Path

# ---- per-repository settings ------------------------------------------------------------------
UPSTREAM_URL = "https://github.com/qiin2333/moonlight-vplus.git"
UPSTREAM_BRANCH = "master"
FORK_URL = "https://github.com/muzi-latentera/moonlight-vplus.git"
PACKAGE = "com.limelight.crete"
GRADLE_DIR = ""
GRADLE_TASKS = [":app:assembleNonRootCrete"]
APK_GLOB = "app/build/outputs/apk/nonRoot/crete/*.apk"
# Re-generate the neutral look (anime art and pink theme replaced) for anything upstream added.
POST_MERGE = [[sys.executable, "tools/crete/make-neutral-overlay.py"]]
# ------------------------------------------------------------------------------------------------

ROOT = Path(__file__).resolve().parents[2]


def run(*args, cwd=ROOT, check=True, capture=False):
    print("$", " ".join(str(a) for a in args), flush=True)
    result = subprocess.run([str(a) for a in args], cwd=cwd, check=False, text=True,
                            capture_output=capture)
    if check and result.returncode != 0:
        if capture:
            sys.stderr.write((result.stdout or "") + (result.stderr or ""))
        sys.exit(f"stopped: {' '.join(str(a) for a in args)} exited {result.returncode}")
    return result


def git(*args, check=True):
    return run("git", *args, check=check, capture=True).stdout.strip()


def ensure_remote(name, url):
    remotes = git("remote").split()
    if name not in remotes:
        git("remote", "add", name, url)


def sdk_tool(name):
    home = os.environ.get("ANDROID_HOME") or os.environ.get("ANDROID_SDK_ROOT")
    if not home:
        return shutil.which(name)
    if name == "adb":
        exe = Path(home) / "platform-tools" / ("adb.exe" if os.name == "nt" else "adb")
        return str(exe) if exe.exists() else shutil.which("adb")
    tools = sorted((Path(home) / "build-tools").glob("*"), key=lambda p: [int(x) if x.isdigit() else 0 for x in p.name.split(".")])
    for folder in reversed(tools):
        exe = folder / (name + (".bat" if os.name == "nt" else ""))
        if exe.exists():
            return str(exe)
    return shutil.which(name)


def signer_of_apk(apk):
    apksigner = sdk_tool("apksigner")
    if not apksigner:
        return None
    out = run(apksigner, "verify", "--print-certs", apk, capture=True, check=False).stdout
    for line in out.splitlines():
        if "certificate SHA-256 digest" in line:
            return line.split(":")[-1].strip().lower()
    return None


def signer_on_device(adb, serial):
    out = run(adb, "-s", serial, "shell", "pm", "path", PACKAGE, capture=True, check=False).stdout.strip()
    if not out.startswith("package:"):
        return "not-installed"
    remote = out.splitlines()[0].split(":", 1)[1]
    local = ROOT / "build" / "crete-device-copy.apk"
    local.parent.mkdir(parents=True, exist_ok=True)
    run(adb, "-s", serial, "pull", remote, local, capture=True)
    signer = signer_of_apk(local)
    local.unlink(missing_ok=True)
    return signer

def prepare():
    """Upstream builds from submodules plus the AlkaidLab audio-haptics SDK at the commit pinned in
    its own CI file. Read that pin each time, so the build follows upstream's choice."""
    # Nested submodules (pyrowave > Granite > astc-encoder) pass Windows' 260-character path limit;
    # `-c core.longpaths=true` applies to this command and the git processes it starts, nothing else.
    long_paths = ["-c", "core.longpaths=true"] if os.name == "nt" else []
    git(*long_paths, "submodule", "sync", "--recursive")
    run("git", *long_paths, "submodule", "update", "--init", "--recursive")
    ci = (ROOT / ".github/workflows/android-ci.yml").read_text("utf-8")
    ref = next((line.split(":", 1)[1].split("#")[0].strip() for line in ci.splitlines()
                if line.strip().startswith("AUDIO_HAPTICS_SDK_REF:")), None)
    if not ref:
        sys.exit("stopped: AUDIO_HAPTICS_SDK_REF not found in .github/workflows/android-ci.yml")
    sdk = ROOT / ".deps" / "moonlight-audio-haptics"
    if not (sdk / ".git").exists():
        sdk.parent.mkdir(parents=True, exist_ok=True)
        run("git", "clone", "--quiet", "https://github.com/AlkaidLab/moonlight-audio-haptics.git", sdk)
    run("git", "fetch", "--quiet", "origin", ref, cwd=sdk)
    run("git", "checkout", "--quiet", "--detach", ref, cwd=sdk)
    exclude = ROOT / ".git" / "info" / "exclude"
    if "/.deps/" not in exclude.read_text("utf-8"):
        with exclude.open("a", encoding="utf-8") as handle:
            handle.write("\n/.deps/\n")
    os.environ["AUDIO_HAPTICS_SDK_DIR"] = str(sdk)
    print(f"audio-haptics SDK at {ref[:10]}")

def main():
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--install", metavar="SERIAL", help="adb install the build on this device")
    parser.add_argument("--push", action="store_true", help="push crete to the fork after a good build")
    parser.add_argument("--no-merge", action="store_true", help="build the current crete without merging")
    args = parser.parse_args()

    if git("status", "--porcelain", "--ignore-submodules"):
        sys.exit("stopped: the working tree has changes; commit or stash them first")
    ensure_remote("fork", FORK_URL)
    ensure_remote("upstream", UPSTREAM_URL)
    git("checkout", "crete")
    git("fetch", "fork", "crete")
    git("merge", "--ff-only", "fork/crete")

    if not args.no_merge:
        git("fetch", "upstream", UPSTREAM_BRANCH)
        behind = git("rev-list", "--count", f"HEAD..upstream/{UPSTREAM_BRANCH}")
        print(f"crete is {behind} commit(s) behind upstream/{UPSTREAM_BRANCH}")
        if behind != "0":
            before = git("rev-parse", "HEAD")
            merged = run("git", "merge", "--no-ff", "--no-edit", "-m",
                         f"Merge upstream {UPSTREAM_BRANCH} into crete", f"upstream/{UPSTREAM_BRANCH}",
                         check=False, capture=True)
            if merged.returncode != 0:
                conflicts = git("diff", "--name-only", "--diff-filter=U", check=False)
                print("CONFLICTS - resolve, `git commit`, then rerun with --no-merge:\n  " +
                      "\n  ".join(conflicts.splitlines() or ["(see git status)"]))
                sys.exit(2)
            for command in POST_MERGE:
                run(*command)
            if git("status", "--porcelain"):
                git("add", "-A")
                git("commit", "-m", "CreteOS build: refresh generated overlay after upstream merge")
            changed = git("diff", "--stat", before, "HEAD").splitlines()
            print(f"merged: {changed[-1] if changed else 'no file changes'}")

    prepare()
    project = ROOT / GRADLE_DIR if GRADLE_DIR else ROOT
    # Windows does not search the child's working folder, so name the wrapper by its full path.
    run(project / ("gradlew.bat" if os.name == "nt" else "gradlew"), *GRADLE_TASKS, "--console=plain", cwd=project)
    apks = sorted(ROOT.glob(APK_GLOB), key=lambda p: p.stat().st_mtime)
    if not apks:
        sys.exit(f"stopped: no APK matched {APK_GLOB}")
    apk = apks[-1]
    digest = hashlib.sha256(apk.read_bytes()).hexdigest()
    signer = signer_of_apk(apk)
    print(f"APK     {apk}\nSHA-256 {digest}\nsigner  {signer or 'unknown (apksigner not found)'}\ncommit  {git('rev-parse', '--short', 'HEAD')}")

    if args.install:
        adb = sdk_tool("adb")
        if not adb:
            sys.exit("stopped: adb not found")
        on_device = signer_on_device(adb, args.install)
        if on_device not in ("not-installed", signer):
            sys.exit(f"stopped: the device copy is signed by {on_device}, this build by {signer}. "
                     "Installing needs an uninstall, which loses its pairing/sign-in: ask the owner first.")
        top = run(adb, "-s", args.install, "shell", "dumpsys activity activities | grep topResumedActivity",
                  capture=True, check=False).stdout
        if PACKAGE in top:
            sys.exit("stopped: the app is in front on the device (the owner may be playing); try later")
        run(adb, "-s", args.install, "install", "-r", apk)

    if args.push:
        git("push", "fork", "crete")
        print("pushed crete to the fork")


if __name__ == "__main__":
    main()
