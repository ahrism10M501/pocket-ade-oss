"""Claude transcripts: how many background tasks reached a task-notification and an answer, per entrypoint.

sdk-ts is Zed and Pocket (ACP); sdk-cli includes `claude -p`, which exits before late notifications by design.
    python3 -m server.tests.history_background [days]
"""
import collections, glob, json, os, re, sys, time
days = float(sys.argv[1]) if len(sys.argv) > 1 else 14
LAUNCH = re.compile(r"running in background with ID: ([a-z0-9]+)")
NOTE = re.compile(r"<task-id>([a-z0-9]+)</task-id>")
cut = time.time() - days * 86400
stat = collections.defaultdict(collections.Counter)
for f in glob.glob(os.path.expanduser("~/.claude/projects/*/*.jsonl")):
    if os.path.getmtime(f) < cut:
        continue
    ep = collections.Counter(); launched = {}; delivered = set(); answered = set(); pending = set()
    for line in open(f, errors="replace"):
        try:
            d = json.loads(line)
        except ValueError:
            continue
        if d.get("entrypoint"):
            ep[d["entrypoint"]] += 1
        t = d.get("type")
        text = json.dumps(d.get("message", ""), ensure_ascii=False) if t in ("user", "assistant") else ""
        if t == "user":
            for m in LAUNCH.finditer(text):
                launched.setdefault(m.group(1), d.get("timestamp"))
            if "<task-notification>" in text:
                ids = set(NOTE.findall(text)) & set(launched)
                delivered |= ids; pending |= ids
        elif t == "assistant" and pending:
            answered |= pending; pending = set()
    if not launched:
        continue
    kind = ep.most_common(1)[0][0] if ep else "?"
    s = stat[kind]
    s["files"] += 1; s["launched"] += len(launched)
    s["notified"] += len(delivered); s["answered"] += len(answered)
for kind, s in sorted(stat.items()):
    n = s["launched"]
    print(f"{kind:8s} 기록 {s['files']:3d}  백그라운드 {n:4d}  알림 도착 {s['notified']:4d} ({s['notified']/n:.0%})  알림 뒤 응답 {s['answered']:4d} ({s['answered']/n:.0%})")
