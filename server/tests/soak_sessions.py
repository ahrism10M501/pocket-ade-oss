"""Session-survival metric for Pocket: do conversations stay alive while their background work runs?

Runs Pocket's own App in this process with a private state directory (the running daemon is not touched)
against the installed Claude or Codex ACP agent, so the result reflects the real agents and real tokens.

Claude (default): N conversations at once each start `sleep T; touch <marker>` with run_in_background,
end the turn, and must answer WOKE-<i> by themselves when the task-notification arrives. One trial passes when
  survived  the marker file appears (the background process was not killed)
  woke      WOKE-<i> is recorded in Pocket after the first turn ended (the agent reacted to the notification)
  finished  Pocket marked a finished status after the wake (the phone gets a completion notice)
  no_close  Pocket sent no session/close for that conversation before it woke
and the whole run passes when every trial passes, the agent never disconnected and the loop logged no exception.

Codex (--agent codex): N conversations answer once, go idle, and after --idle seconds an outside
`codex exec resume <id>` must succeed (Pocket released Codex's lock so Zed or a terminal can continue it).

Outside (--agent outside): a terminal `claude -p --resume <id>` adds a code word to a conversation Pocket holds;
Pocket must notice (stale or released) and its next answer must name that word.

    python3 -m server.tests.soak_sessions --sessions 4 --sleep 150 --rounds 1
    python3 -m server.tests.soak_sessions --agent codex --sessions 2 --idle 30
    python3 -m server.tests.soak_sessions --agent outside --sessions 2
"""
import argparse
import asyncio
import collections
import json
import os
from pathlib import Path
import subprocess
import sys
import time

# Started from a Claude Code session, the agent would otherwise think it is a nested child of that session.
for key in list(os.environ):
    if key == "CLAUDECODE" or key.startswith("CLAUDE_CODE_") or key in {"CLAUDE_PID", "CLAUDE_EFFORT", "AI_AGENT"}:
        os.environ.pop(key)

from server.pocket_ade import App  # noqa: E402

PROMPT = ("This conversation is a connection test. Use the Bash tool exactly once with run_in_background set to true "
          "to run: `sleep {sleep}; touch {marker}`. Do not wait for it and do not check on it. Right after starting it, "
          "reply with the single word STARTED-{i} and end your turn. Later, when you are told that this background task "
          "has completed, reply with the single word WOKE-{i} and nothing else.")


def texts_after_first_turn(app, sid):
    """Agent text recorded after the conversation's first turn_complete."""
    out, seen = [], False
    for e in app.store.events(sid):
        if e["kind"] == "turn_complete":
            seen = True
        elif seen and e["kind"] == "agent_message_chunk":
            content = e["payload"].get("content") or {}
            out.append(str(content.get("text", "")))
    return "".join(out)


def first_text(app, sid):
    return "".join(str((e["payload"].get("content") or {}).get("text", ""))
                   for e in app.store.events(sid) if e["kind"] == "agent_message_chunk")


def children(pid):
    """Direct child processes of the agent runtime (one `claude` per open Claude conversation)."""
    n = 0
    for d in Path("/proc").iterdir():
        if d.name.isdigit():
            try:
                if (d / "stat").read_text().rsplit(")", 1)[1].split()[1] == str(pid):
                    n += 1
            except (OSError, IndexError):
                pass
    return n


class Probe:
    """Wraps App and the agent runtime to record status changes, session/close calls and disconnects."""

    def __init__(self, app, provider):
        self.t0 = time.monotonic()
        self.statuses = collections.defaultdict(list)
        self.closes = collections.defaultdict(list)
        self.disconnects = []
        self.loop_errors = []
        status, disconnected = app.status, app.agent_disconnected
        agent = app.get_agent(provider)
        call = agent.call

        def on_status(session, value, finished=False, **detail):
            self.statuses[session.id].append((self.now(), value, bool(finished)))
            return status(session, value, finished, **detail)

        def on_disconnect(p="claude"):
            self.disconnects.append((self.now(), p))
            return disconnected(p)

        async def on_call(method, params=None, *a, **k):
            if method == "session/close":
                self.closes[(params or {}).get("sessionId")].append(self.now())
            return await call(method, params, *a, **k)

        app.status, app.agent_disconnected, agent.call = on_status, on_disconnect, on_call
        asyncio.get_running_loop().set_exception_handler(lambda _, ctx: self.loop_errors.append(str(ctx.get("message"))))

    def now(self):
        return round(time.monotonic() - self.t0, 1)


MODEL = {"name": None}


async def new_session(app, root, provider):
    view = await app.dispatch("sessions.new", {"cwd": str(root), "agent": provider})
    if provider == "claude" and MODEL["name"]:
        # Pocket restores the profile's model over ANTHROPIC_MODEL, so pick it the way the phone does.
        for option in app.sessions[view["id"]].native.get("configOptions", []):
            if option.get("category") == "model":
                values = [o.get("value") for o in option.get("options", []) if MODEL["name"] in str(o.get("value", "")).lower()]
                if values:
                    await app.dispatch("sessions.configure", {"id": view["id"], "configId": option["id"], "value": values[0]})
    return view["id"]


async def wait_turn(app, sid, timeout):
    task = app.sessions[sid].task
    if task:
        await asyncio.wait_for(asyncio.shield(task), timeout)


async def claude_round(app, probe, root, args, rnd, log):
    sids = [await new_session(app, root, "claude") for _ in range(args.sessions)]
    markers = [root / f"done-r{rnd}-{i}" for i in range(args.sessions)]
    for i, sid in enumerate(sids):
        text = PROMPT.format(sleep=args.sleep, marker=markers[i], i=i)
        await app.dispatch("sessions.prompt", {"id": sid, "text": text})
    await asyncio.gather(*(wait_turn(app, sid, 300) for sid in sids), return_exceptions=True)
    ended = probe.now()
    log(f"round {rnd}: {len(sids)} turns ended at {ended}s; waiting up to {args.sleep + args.wake}s")
    trials = [{"round": rnd, "i": i, "session": sid, "started": f"STARTED-{i}" in first_text(app, sid),
               "turn_end": ended, "done_at": None, "woke_at": None} for i, sid in enumerate(sids)]
    deadline = time.monotonic() + args.sleep + args.wake
    agent = app.get_agent("claude")
    while time.monotonic() < deadline:
        for t, m in zip(trials, markers):
            if t["done_at"] is None and m.exists():
                t["done_at"] = probe.now()
            if t["woke_at"] is None and f"WOKE-{t['i']}" in texts_after_first_turn(app, t["session"]):
                t["woke_at"] = probe.now()
        if all(t["woke_at"] and t["done_at"] for t in trials):
            break
        pid = agent.process.pid if agent.process and agent.process.returncode is None else None
        log(f"  t={probe.now()}s done={sum(bool(t['done_at']) for t in trials)} woke={sum(bool(t['woke_at']) for t in trials)} "
            f"claude processes={children(pid) if pid else 0} closes={sum(len(probe.closes[s]) for s in sids)}")
        await asyncio.sleep(10)
    for t in trials:
        sid, woke = t["session"], t["woke_at"]
        t["survived"] = t["done_at"] is not None
        t["woke"] = woke is not None
        # The first finished status ends the turn that started the task; the wake must bring a second one.
        t["statuses"] = probe.statuses[sid]
        t["finished"] = bool(woke and sum(f for _, _, f in probe.statuses[sid]) >= 2)
        before = [c for c in probe.closes[sid] if woke is None or c < woke]
        t["closes_before_wake"] = before
        t["no_close"] = not before
        t["pass"] = t["survived"] and t["woke"] and t["finished"] and t["no_close"]
    return trials


def codex_command():
    from server.acp_runtime import discover_agent
    command, _ = discover_agent(provider="codex")
    launcher = Path(command[-1]).resolve()
    script = next(p / "@openai/codex/bin/codex.js" for p in launcher.parents if p.name == "node_modules")
    return [command[0], str(script)]


async def codex_round(app, probe, root, args, rnd, log):
    sids = [await new_session(app, root, "codex") for _ in range(args.sessions)]
    for i, sid in enumerate(sids):
        await app.dispatch("sessions.prompt", {"id": sid, "text": f"Reply with the single word READY-{i}."})
    await asyncio.gather(*(wait_turn(app, sid, 300) for sid in sids), return_exceptions=True)
    log(f"round {rnd}: codex turns ended at {probe.now()}s; outside resume after {args.idle}s idle")
    await asyncio.sleep(args.idle)
    codex = codex_command()
    trials = []
    for i, sid in enumerate(sids):
        t0 = time.monotonic()
        proc = await asyncio.create_subprocess_exec(*codex, "exec", "--skip-git-repo-check", "-s", "read-only", "resume", sid,
            f"Reply with the single word OUTSIDE-{i}.", cwd=str(root), stdout=asyncio.subprocess.PIPE,
            stderr=asyncio.subprocess.STDOUT)
        try:
            out, _ = await asyncio.wait_for(proc.communicate(), 180)
        except asyncio.TimeoutError:
            proc.kill()
            out = b"(timeout)"
        text = out.decode(errors="replace")
        ok = proc.returncode == 0 and f"OUTSIDE-{i}" in text
        trials.append({"round": rnd, "i": i, "session": sid, "resumed": ok, "seconds": round(time.monotonic() - t0, 1),
                       "closes": probe.closes[sid], "tail": text.strip().splitlines()[-3:], "pass": ok})
    return trials


def claude_cli():
    from server.acp_runtime import discover_agent
    command, _ = discover_agent(provider="claude")
    return str(Path(command[0]).parent / "claude")


async def outside_round(app, probe, root, args, rnd, log):
    """Gate D: a terminal continues a conversation Pocket holds; Pocket's next answer must know what it added."""
    sids = [await new_session(app, root, "claude") for _ in range(args.sessions)]
    for i, sid in enumerate(sids):
        await app.dispatch("sessions.prompt", {"id": sid, "text": f"Reply with the single word READY-{i}."})
    await asyncio.gather(*(wait_turn(app, sid, 300) for sid in sids), return_exceptions=True)
    cli = claude_cli()
    trials = []
    for i, sid in enumerate(sids):
        # Long enough (sleep 6) for Pocket's 3-second scan of running CLIs to see it. Started by systemd like a
        # terminal would be: a child of this process would count as Pocket's own agent.
        proc = await asyncio.create_subprocess_exec("systemd-run", "--user", "--wait", "--pipe", "--collect", "--quiet",
            "-p", f"WorkingDirectory={root}", cli, "-p", "--resume", sid, "--model", args.model,
            "--allowedTools", "Bash(sleep:*)", "--", f"Run `sleep 6` with the Bash tool, then remember the code word PURPLE-{i} and reply OK.",
            cwd=str(root), stdout=asyncio.subprocess.PIPE, stderr=asyncio.subprocess.STDOUT)
        out, _ = await asyncio.wait_for(proc.communicate(), 180)
        outside_ok = proc.returncode == 0
        await asyncio.sleep(5)
        # Pocket either marked its copy stale or already released it; both make it reload.
        handled = app.sessions[sid].stale or not app.sessions[sid].loaded
        before = len(first_text(app, sid))
        await app.dispatch("sessions.prompt", {"id": sid, "text": "What code word did I give you most recently? Reply with just the word."})
        await wait_turn(app, sid, 300)
        answer = first_text(app, sid)[before:]
        ok = outside_ok and handled and f"PURPLE-{i}" in answer
        log(f"  outside {i}: cli={'ok' if outside_ok else out.decode(errors='replace')[-200:]} handled={handled} answer={answer.strip()[:60]!r}")
        trials.append({"round": rnd, "i": i, "session": sid, "outside_ok": outside_ok, "handled": handled,
                       "answer": answer.strip()[:200], "pass": ok})
    return trials


async def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--agent", choices=["claude", "codex", "outside"], default="claude", help="outside: gate D with Claude")
    ap.add_argument("--sessions", type=int, default=4, help="conversations at once")
    ap.add_argument("--rounds", type=int, default=1)
    ap.add_argument("--sleep", type=int, default=150, help="background task length (s); longer than Pocket's release window")
    ap.add_argument("--wake", type=int, default=90, help="extra time allowed for the notification and the answer (s)")
    ap.add_argument("--idle", type=int, default=90, help="codex: idle time before the outside resume (s)")
    ap.add_argument("--model", default="haiku", help="claude: ANTHROPIC_MODEL for the test conversations")
    ap.add_argument("--out", default="/tmp/pocket-soak")
    args = ap.parse_args()
    MODEL["name"] = args.model.lower() if args.agent != "codex" else None
    run = Path(args.out) / time.strftime("%Y%m%d-%H%M%S")
    root, state = run / "root", run / "state"
    root.mkdir(parents=True)
    logf = (run / "progress.log").open("w")

    def log(line):
        print(line, flush=True)
        logf.write(line + "\n")
        logf.flush()

    app = App(state, [root])
    app.start()
    probe = Probe(app, "claude" if args.agent == "outside" else args.agent)
    rounds = {"claude": claude_round, "codex": codex_round, "outside": outside_round}[args.agent]
    trials = []
    try:
        for rnd in range(args.rounds):
            trials += await rounds(app, probe, root, args, rnd, log)
    finally:
        disconnects = list(probe.disconnects)  # app.close() itself disconnects the agent; that one does not count.
        await app.close()
    passed = sum(t["pass"] for t in trials)
    keys = {"claude": ["survived", "woke", "finished", "no_close"], "codex": ["resumed"], "outside": ["outside_ok", "handled"]}[args.agent]
    summary = {"agent": args.agent, "sessions": args.sessions, "rounds": args.rounds, "trials": len(trials), "passed": passed,
               **{k: sum(t[k] for t in trials) for k in keys},
               "disconnects": len(disconnects), "loop_errors": probe.loop_errors,
               "run_pass": passed == len(trials) and not disconnects and not probe.loop_errors}
    (run / "result.json").write_text(json.dumps({"summary": summary, "trials": trials, "args": vars(args)}, indent=1, ensure_ascii=False))
    log(json.dumps(summary, ensure_ascii=False))
    log(f"RESULT {run / 'result.json'}")
    return 0 if summary["run_pass"] else 1


if __name__ == "__main__":
    sys.exit(asyncio.run(main()))
