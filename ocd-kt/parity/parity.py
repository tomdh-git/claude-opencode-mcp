#!/usr/bin/env python3
"""parity.py - compare the daemon's Kotlin ticking with the python scripts it replaces, on the current repository data.

    python parity/parity.py [--scripts DIR] [--repo REPO] [--work DIR] [--reopen N] [--parts 123]

DIR holds overnight_check.py, checklist_status.py and finish.py to compare against; by default the ones in the repository.
Part 1 compares every pure decision on a snapshot of the repository data (a live pipeline changes the real files mid-run).
Part 2 builds two identical sandbox copies, re-opens N ticked items, replaces the gate / liftcheck / generator / mirror tools with deterministic fakes, runs the old script
in one and the daemon code in the other (twice, so cache hits are covered), and compares every file they write and both reports.
Part 3 does the same for the finish handler. The running daemon is never contacted and the real repository is never written."""
import argparse, glob, hashlib, io, json, os, random, re, shutil, subprocess, sys, datetime, contextlib

HERE = os.path.dirname(os.path.abspath(__file__))
OCD = os.path.dirname(HERE)
ap = argparse.ArgumentParser()
ap.add_argument("--scripts")
ap.add_argument("--repo", default="C:/Users/Atomi/Desktop/BlueySenseV2")
ap.add_argument("--work", default=os.path.join(OCD, "build", "parity-work"))
ap.add_argument("--reopen", type=int, default=350)
ap.add_argument("--parts", default="123")
A = ap.parse_args()
A.repo, A.work = (os.path.abspath(p) for p in (A.repo, A.work))
JAVA_HOME = os.environ.get("JAVA_HOME", "C:/Program Files/Eclipse Adoptium/jdk-17.0.21.10002-hotspot")
bad = []


def script(name):
    """an old script: from --scripts, else the repository's copy (its delegate-to-daemon shim is bypassed here: OCD_DIRECT, stubbed status)"""
    if A.scripts:
        return os.path.abspath(os.path.join(A.scripts, name))
    return os.path.join(A.repo, "tools", "ctx" if name == "finish.py" else "", name)


def check(name, expected, got):
    if expected != got:
        bad.append(name)
        x, y = str(expected), str(got)
        at = next((i for i in range(min(len(x), len(y))) if x[i] != y[i]), min(len(x), len(y)))
        at = max(0, at - 120)
        print("DIFF %s (from char %d)\n   python: %r\n   kotlin: %r" % (name, at, x[at:at + 400], y[at:at + 400]))


def kotlin(repo, *args):
    cp = open(os.path.join(OCD, "build", "parity.classpath"), encoding="utf-8").read()
    state = os.path.join(A.work, "ocd-state")
    os.makedirs(state, exist_ok=True)
    env = dict(os.environ, OCD_REPO=repo, OCD_DIR=state, PYTHONUTF8="1")
    r = subprocess.run([os.path.join(JAVA_HOME, "bin", "java"), "-Dfile.encoding=UTF-8", "-cp", cp, "ocd.ParityKt", *args], env=env, capture_output=True, timeout=3600)
    if r.returncode:
        sys.exit("kotlin %s failed:\n%s" % (args[0], r.stderr.decode("utf-8", "replace")[-3000:]))
    return r.stdout.decode("utf-8", "replace").replace("\r\n", "\n")


def load_script(name, as_path):
    """the functions of an original script, without running its main"""
    src = open(script(name), encoding="utf-8").read()
    src = re.sub(r"(?m)^main\(\)\s*$", "", src)
    ns = {"__file__": as_path, "__name__": "orig_" + name[:-3]}
    cwd = os.getcwd()
    exec(compile(src, name, "exec"), ns)
    os.chdir(cwd)
    return ns


def read(p):
    return open(p, encoding="utf-8", errors="replace").read()


def sha(s):
    return hashlib.sha1(s.encode("utf-8")).hexdigest()


# ------------------------------------------------------------------ part 1: pure decisions
def snapshot(box):
    """a frozen copy of everything the pure decisions read, modification times kept"""
    shutil.rmtree(box, ignore_errors=True)
    os.makedirs(box + "/docs/progress/gate")
    os.makedirs(box + "/tools/ctx")
    os.makedirs(box + "/docs/data")
    shutil.copytree(A.repo + "/docs/data/native_chunks", box + "/docs/data/native_chunks")
    shutil.copytree(A.repo + "/src/client/features/render/native", box + "/src/client/features/render/native")
    rels = ["docs/RENDER_CHECKLIST.md", "docs/data/native_functions.tsv", "docs/progress/DIGEST.md", "docs/progress/build_native.log", "docs/progress/gate/tickcache.json"]
    rels += [os.path.relpath(f, A.repo) for f in glob.glob(A.repo + "/docs/progress/oc_U-E*.md")]
    for rel in rels:
        if os.path.exists(os.path.join(A.repo, rel)):
            shutil.copy2(os.path.join(A.repo, rel), os.path.join(box, rel))


def part1():
    snap = os.path.join(A.work, "snap")
    snapshot(snap)
    out = os.path.join(A.work, "dump.json")
    kotlin(snap, "dump", out)
    k = json.load(open(out, encoding="utf-8"))
    oc = load_script("overnight_check.py", os.path.join(snap, "tools", "overnight_check.py"))
    fin = load_script("finish.py", os.path.join(snap, "tools", "ctx", "finish.py"))
    os.chdir(snap)
    reports = sorted(glob.glob("docs/progress/oc_U-E*.md"))
    n = 0
    for f in reports:
        b = os.path.basename(f)
        if b not in k["closes"]:
            continue
        check("closes " + b, list(oc["closes"](f)), k["closes"][b])
        t = fin["read_progress"](f)
        u = fin["extract_unresolved_call"](t)
        yes, no = fin["extract_closes"](t)
        new = None
        if no is not None and fin["extract_liftcheck_ok"](t):
            sub = re.sub(r"CLOSES\?\s*NO[^\n]*\s*$", "CLOSES? YES (auto: gate OK, liftcheck OK, no unresolved call; tools/ctx/finish.py)\n", t.rstrip() + "\n")
            if sub != t.rstrip() + "\n":
                new = sha(sub)
        check("finish " + b, [bool(u), new], k["finish"][b])
        n += 1
    print("part1: %d reports (closes, finish parsing)" % n)

    text = open("docs/RENDER_CHECKLIST.md", encoding="utf-8").read()
    allopen = re.sub(r"(?m)^- \[x\] ", "- [ ] ", text)
    for i, v in k["stamps"].items():
        h = re.match(r"X[1-7]\.([0-9a-f]+)", i).group(1)
        f = "docs/progress/oc_U-E%s.md" % i
        srcs = glob.glob("src/client/features/render/native/**/*%s*" % h, recursive=True)
        check("stamp " + i, "|".join(str(int(os.path.getmtime(x))) for x in [f] + sorted(srcs)), v)
    cache = json.load(open("docs/progress/gate/tickcache.json")) if os.path.exists("docs/progress/gate/tickcache.json") else {}
    same = sum(1 for i, v in cache.items() if k["stamps"].get(i) == v[0])
    print("part1: %d source stamps; %d of %d existing tickcache entries still match the current files" % (len(k["stamps"]), same, len(cache)))

    # plan_ok reads the checklist from disk and only matches open lines: give it the all-open text
    real_open = open
    oc["open"] = lambda p, *a, **kw: io.StringIO(allopen) if p == "docs/RENDER_CHECKLIST.md" else real_open(p, *a, **kw)
    for i, v in k["plans"].items():
        check("plan " + i, oc["plan_ok"](i), v)
    del oc["open"]
    for i, v in k["density"].items():
        m = re.search(r"^- \[ \] %s .*?range (0x[0-9a-f]+)\.\.(0x[0-9a-f]+)" % re.escape(i), allopen, re.M)
        check("density " + i, oc["chunk_density_fail"](m.group(1), m.group(2)), v)
    print("part1: %d chunk plans, %d chunk density checks" % (len(k["plans"]), len(k["density"])))

    opn = re.findall(r"^- \[ \] (\S+) ", text, re.M)
    check("open ids", opn, k["open"])
    for i in opn:
        t2 = re.sub(r"^- \[ \] " + re.escape(i) + r" (.*)$", lambda m: "- [x] %s %s | DONE 2000-01-01 oc_U-E%s.md gate OK" % (i, m.group(1), i), text, count=1, flags=re.M)
        check("tick " + i, sha(t2), k["ticks"].get(i))
    print("part1: %d open ids, %d tick rewrites" % (len(opn), len(k["ticks"])))

    # the STATUS block: the original script on a private copy
    box = os.path.join(A.work, "status")
    for note, key in (("parity note", "statusNote"), (None, "statusPlain")):
        shutil.rmtree(box, ignore_errors=True)
        os.makedirs(box + "/docs/data")
        shutil.copy2("docs/data/native_functions.tsv", box + "/docs/data/")
        shutil.copy2("docs/RENDER_CHECKLIST.md", box + "/docs/")
        r = subprocess.run([sys.executable, script("checklist_status.py")] + ([note] if note is not None else []), cwd=box, capture_output=True, text=True, env=dict(os.environ, OCD_DIRECT="1", PYTHONUTF8="1"))
        if r.returncode:
            sys.exit(r.stderr)
        check(key, read(box + "/docs/RENDER_CHECKLIST.md"), k[key])
    open(box + "/docs/RENDER_CHECKLIST.md", "w", encoding="utf-8").write(allopen)
    r = subprocess.run([sys.executable, script("checklist_status.py"), ""], cwd=box, capture_output=True, text=True, env=dict(os.environ, OCD_DIRECT="1", PYTHONUTF8="1"))
    check("status line, all open", r.stdout.strip(), k["statusAllOpen"])
    print("part1: STATUS block with and without a note, summary line")

    d = open("docs/progress/DIGEST.md", encoding="utf-8").read() if os.path.exists("docs/progress/DIGEST.md") else ""
    nh = re.search(r"## NEEDS HINT \((\d+)\)[^\n]*\n(.*?)\n\n", d, re.S)
    check("needs hint", "NEEDS HINT: " + nh.group(2).replace("\n", " ")[:600] if nh and nh.group(1) != "0" else None, k.get("needsHint"))
    build = None
    if os.path.exists("docs/progress/build_native.log"):
        t = open("docs/progress/build_native.log", encoding="utf-8", errors="ignore").read()
        build = "build: " + ("OK" if "EXIT 0" in t and "error" not in t.lower().split("exit")[0][-3000:] else "FAILED: " + (re.findall(r".*error.*", t)[:1] or ["?"])[0][:200])
    check("build line", build, k.get("build"))
    os.chdir(OCD)


# ------------------------------------------------------------------ parts 2 and 3: sandboxes
FAKE_GATE = r'''import hashlib, os, re, sys
arg = sys.argv[1]
n = int(hashlib.md5(arg.encode()).hexdigest(), 16) % 10
m = re.fullmatch(r"0x([0-9a-f]+)(\.c\d+)?", arg)
rva = "0x%X%s" % (int(m.group(1), 16), m.group(2) or "")
with open("docs/progress/gate_calls.log", "a") as f: f.write(arg + "\n")
if n == 9:
    raise RuntimeError("fake gate crash for " + arg)
os.makedirs("docs/progress/gate", exist_ok=True)
with open("docs/progress/gate/%s.log" % rva, "w") as f:
    f.write("=== cppsyntax ===\n" + "".join("  file.cpp(%d): error C2065: x%d\n" % (i, i) for i in range(20 if n == 8 else 3)) + "LIFTCHECK FAIL line\nfine line\n")
if n >= 6:
    print("GATE FAIL %s: cppsyntax failed; %s" % (rva, "z" * (400 if n == 7 else 10))); sys.exit(1)
print("GATE OK %s" % rva)
'''
FAKE_LIFTCHECK = r'''import hashlib, sys
if int(hashlib.md5(" ".join(sys.argv[1:]).encode()).hexdigest(), 16) % 5 == 0:
    print("LIFTCHECK FAIL %s\n  missing 0x10  call x\n  missing 0x20  call y\n  missing 0x30  call z" % sys.argv[-1]); sys.exit(1)
print("LIFTCHECK OK")
'''
FAKE_TOOL = r'''import sys
with open("docs/progress/%s.log", "a") as f: f.write(" ".join(sys.argv[1:]) + "\n")
'''


def put(path, text):
    os.makedirs(os.path.dirname(path), exist_ok=True)
    with open(path, "w", encoding="utf-8") as f:
        f.write(text)


def build_sandbox(box):
    shutil.rmtree(box, ignore_errors=True)
    rng = random.Random(7)
    os.makedirs(box + "/docs/progress")
    put(box + "/.parity-sandbox", "")
    text = open(A.repo + "/docs/RENDER_CHECKLIST.md", encoding="utf-8").read()
    have = {os.path.basename(f)[len("oc_U-E"):-3] for f in glob.glob(A.repo + "/docs/progress/oc_U-E*.md")}
    ticked = [i for i in re.findall(r"^- \[x\] (\S+) ", text, re.M) if i in have]
    by_kind = {}
    for i in ticked:
        by_kind.setdefault("chunk" if re.search(r"\.c\d+$", i) else "plan" if i.endswith(".plan") else "other", []).append(i)
    pick = rng.sample(by_kind.get("chunk", []), min(60, len(by_kind.get("chunk", [])))) + rng.sample(by_kind.get("plan", []), min(30, len(by_kind.get("plan", []))))
    pick += rng.sample(by_kind.get("other", []), min(max(A.reopen - len(pick), 0), len(by_kind.get("other", []))))
    for i in pick:
        text = re.sub(r"(?m)^- \[x\] " + re.escape(i) + r" ", "- [ ] %s " % i, text, count=1)
    put(box + "/docs/RENDER_CHECKLIST.md", text)
    shutil.copy2(box + "/docs/RENDER_CHECKLIST.md", box + "/docs/RENDER_NATIVE_CHECKLIST.md")
    os.makedirs(box + "/docs/data")
    shutil.copy2(A.repo + "/docs/data/native_functions.tsv", box + "/docs/data/")
    shutil.copytree(A.repo + "/docs/data/native_chunks", box + "/docs/data/native_chunks")
    shutil.copytree(A.repo + "/src/client/features/render/native", box + "/src/client/features/render/native")
    opn = re.findall(r"^- \[ \] (\S+) ", text, re.M)
    for i in opn:
        f = "/docs/progress/oc_U-E%s.md" % i
        if os.path.exists(A.repo + f):
            shutil.copy2(A.repo + f, box + f)
    for n in ("reviewed.txt", "DIGEST.md", "build_native.log"):
        if os.path.exists(A.repo + "/docs/progress/" + n):
            shutil.copy2(A.repo + "/docs/progress/" + n, box + "/docs/progress/" + n)
    # report shapes the live data may not hold right now
    singles = [i for i in pick if re.fullmatch(r"X[1-7]\.[0-9a-f]+", i)]
    shapes = ["## NEXT\nDONE\n\n## UNRESOLVED CALL\n0x123456 unknown\n\nCLOSES? NO unresolved\n",
              "## NEXT\nDONE\n\n## LIFTCHECK\nLIFTCHECK OK\n## UNRESOLVED CALL\nnone\n\nCLOSES? NO placeholder\n\n",
              "## NEXT\nDONE\n\n## UNRESOLVED CALL\n= none\n\nCLOSES? YES\n",
              "## NEXT\nfinished report\nGATE OK\n",
              "## DONE\n\nCLOSES? YES\n",
              "## NEXT\nDONE\n\nCLOSES? NO real blocker\n",
              "## NEXT\r\nDONE\r\n\r\nLIFTCHECK OK\r\nCLOSES? NO  \r\n"]
    for k, i in enumerate(singles[:42]):
        with open(box + "/docs/progress/oc_U-E%s.md" % i, "w", encoding="utf-8", newline="") as f:
            f.write(shapes[k % len(shapes)])
    # thin some chunk sources so the density check fires
    chunks = [i for i in pick if re.search(r"\.c\d+$", i)]
    markers = set()
    for i in chunks[::4]:
        m = re.search(r"^- \[ \] %s .*?range (0x[0-9a-f]+)\.\.(0x[0-9a-f]+)" % re.escape(i), text, re.M)
        if m:
            markers.add("// CHUNK %s..%s" % (m.group(1), m.group(2)))
    for f in glob.glob(box + "/src/client/features/render/native/**/*.cpp", recursive=True):
        lines = open(f, encoding="utf-8", errors="ignore").readlines()
        if any(l.strip() in markers for l in lines[:6]):
            st = os.stat(f)
            open(f, "w", encoding="utf-8").writelines(lines[:7])
            os.utime(f, (st.st_atime, st.st_mtime))
    put(box + "/tools/ctx/gate.py", FAKE_GATE)
    put(box + "/tools/sigs/liftcheck.py", FAKE_LIFTCHECK)
    put(box + "/tools/native_checklist_gen.py", FAKE_TOOL % "expand")
    put(box + "/tools/resolve_unresolved.py", FAKE_TOOL % "resolve")
    put(box + "/tools/mirror_sync.ps1", "param([switch]$Fix)\nexit 0\n")
    for n, d in (("overnight_check.py", "tools"), ("checklist_status.py", "tools"), ("finish.py", "tools/ctx")):
        shutil.copy2(script(n), "%s/%s/%s" % (box, d, n))
    return pick, singles


RUN_OLD = r'''import re, sys
box = sys.argv[1]
path = box + "/tools/overnight_check.py"
src = re.sub(r"(?m)^main\(\)\s*$", "", open(path, encoding="utf-8").read())
ns = {"__file__": path, "__name__": "orig"}
exec(compile(src, path, "exec"), ns)
ns["BRIDGE"] = box + "/bridge"           # never the live daemon: no status, no ghost cleanup, a private kick file
ns["status"] = lambda: {"units": [], "maxrun": 4}
import os; os.makedirs(box + "/bridge", exist_ok=True)
ns["main"]()
'''


def files(box):
    out = {}
    for rel in ["docs/RENDER_CHECKLIST.md", "docs/RENDER_NATIVE_CHECKLIST.md", "docs/progress/reviewed.txt", "docs/progress/expand.log", "docs/progress/resolve.log", "docs/progress/gate_calls.log"]:
        out[rel] = open(os.path.join(box, rel), "rb").read() if os.path.exists(os.path.join(box, rel)) else None
    for f in sorted(glob.glob(box + "/docs/progress/hints/*")) + sorted(glob.glob(box + "/docs/progress/oc_U-E*.md")):
        out[os.path.relpath(f, box)] = open(f, "rb").read()
    out["stubs"] = sorted(re.sub(r"\.\d{6}$", "", os.path.basename(f)) for f in glob.glob(box + "/docs/progress/stubs/*"))
    c = box + "/docs/progress/gate/tickcache.json"
    # stamps hold modification times of files the two runs move or write at different moments: compare their shape and the verdicts
    out["tickcache"] = {i: (len(v[0].split("|")), v[1], v[2]) for i, v in json.load(open(c)).items()} if os.path.exists(c) else {}
    return out


def compare_files(label, a, b):
    fa, fb = files(a), files(b)
    for k in sorted(set(fa) | set(fb)):
        check("%s: %s" % (label, k), fa.get(k), fb.get(k))
    return fa


def part2():
    a, b = A.work + "/old", A.work + "/new"
    pick, singles = build_sandbox(a)
    shutil.rmtree(b, ignore_errors=True)
    shutil.copytree(a, b)
    runner = A.work + "/run_old.py"
    put(runner, RUN_OLD)
    # the two runs differ only in their folder name and in the time suffix of a moved stub
    stubstamp = lambda s: re.sub(r"(parity-work\S*?[\\/])(old|new)\b", r"\1BOX", re.sub(r"(docs/progress/stubs/\S+?)\.\d{6}", r"\1.T", s))
    for turn in (1, 2):
        r = subprocess.run([sys.executable, runner, a], capture_output=True, env=dict(os.environ, PYTHONUTF8="1", OCD_DIRECT="1"), timeout=3600)
        if r.returncode:
            sys.exit("old script failed:\n" + r.stderr.decode("utf-8", "replace")[-3000:])
        old = r.stdout.decode("utf-8", "replace").replace("\r\n", "\n").strip()
        new = kotlin(b, "pass").strip()
        ol, nl = stubstamp(old).split("\n"), stubstamp(new).split("\n")
        for i in range(max(len(ol), len(nl))):
            x, y = (ol[i] if i < len(ol) else None), (nl[i] if i < len(nl) else None)
            check("pass %d report line %d" % (turn, i), x, y)
        for rel in glob.glob(a + "/docs/progress/hints/*"):
            for box in (a, b):
                p = os.path.join(box, os.path.relpath(rel, a))
                if os.path.exists(p):
                    raw = open(p, "rb").read()
                    cleaned = re.sub(rb"(docs/progress/stubs/\S+?)\.\d{6}", rb"\1.T", raw)
                    if cleaned != raw:
                        open(p, "wb").write(cleaned)
        fa = compare_files("pass %d" % turn, a, b)
        print("part2 pass %d: %d items re-opened; %s; %d hints, %d cache entries, %d stubs, %d gate runs" % (
            turn, len(pick), " | ".join(l.split(":")[0] for l in ol)[:200], len(glob.glob(a + "/docs/progress/hints/*")), len(fa["tickcache"]), len(fa["stubs"]),
            (fa["docs/progress/gate_calls.log"] or b"").count(b"\n")))
    return pick, singles


def part3():
    a, b = A.work + "/old", A.work + "/new"
    _, singles = build_sandbox(a)
    shutil.rmtree(b, ignore_errors=True)
    shutil.copytree(a, b)
    ids = [i for i in singles if os.path.exists(a + "/docs/progress/oc_U-E%s.md" % i)]
    old = {}
    for i in ids:
        r = subprocess.run([sys.executable, a + "/tools/ctx/finish.py", i], capture_output=True, text=True, errors="replace", env=dict(os.environ, PYTHONUTF8="1", OCD_DIRECT="1"))
        old[i] = r.stdout.strip()
    new = dict(l.split(" ", 1) for l in kotlin(b, "finish", *ids).strip().split("\n"))
    crashed = [i for i in ids if new[i].startswith("VERDICT none: gate crashed")]
    for i in ids:
        if i not in crashed:
            check("finish verdict " + i, old[i], new[i])
    # expected difference 1: a gate that gives no verdict writes no hint here (the script turned the traceback into one)
    for i in crashed:
        p = a + "/docs/progress/hints/%s.txt" % i
        if os.path.exists(p):
            os.remove(p)
    # expected difference 2: the script also rewrote a report when only trailing blank lines differed
    for i in ids:
        pa, pb = (x + "/docs/progress/oc_U-E%s.md" % i for x in (a, b))
        if read(pa).rstrip() == read(pb).rstrip():
            shutil.copy2(pb, pa)
    compare_files("finish", a, b)
    from collections import Counter
    print("part3: %d finish runs %s (%d gate crashes, expected difference)" % (len(ids), dict(Counter(v.split(":")[0] for v in new.values())), len(crashed)))


os.makedirs(A.work, exist_ok=True)
env = dict(os.environ, JAVA_HOME=JAVA_HOME)
g = subprocess.run([os.path.join(OCD, "gradlew.bat"), "parityClasspath", "-q", "--console=plain"], cwd=OCD, env=env, capture_output=True, text=True, errors="replace")
if g.returncode:
    sys.exit(g.stdout + g.stderr)
for n, part in (("1", part1), ("2", part2), ("3", part3)):
    if n in A.parts:
        part()
print("RESULT: %s" % ("no differences" if not bad else "%d differences" % len(bad)))
sys.exit(1 if bad else 0)
