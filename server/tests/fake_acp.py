"""Deterministic ACP peer for exercising stream, permission, question and reconnect behavior."""
import json
import os
import sys
import threading
import uuid

cwd = os.environ["POCKET_TEST_ROOT"]
waiting = {}
# Sessions the client closed; a prompt for one fails like a real agent that unloaded it.
closed = []
signed_in = True
# Like real agents, a reloaded session starts from the agent defaults again.
models = {}
modes = {}

def configs(sid):
    return [{"id": "test-model", "name": "Model", "category": "model", "type": "select", "currentValue": models.get(sid, "fast"),
             "options": [{"value": "fast", "name": "Fast model"}, {"value": "deep", "name": "Deep model"}]}]


def mode_state(sid):
    return {"currentModeId": modes.get(sid, "ask"), "availableModes": [
        {"id": "ask", "name": "Ask", "description": "Ask before edits"}, {"id": "plan", "name": "Plan"}]}


printing = threading.Lock()


def emit(value):
    with printing:  # Background work reports from a timer thread.
        print(json.dumps(value), flush=True)


def result(rid, value):
    emit({"jsonrpc": "2.0", "id": rid, "result": value})


def update(sid, kind, **values):
    emit({"jsonrpc": "2.0", "method": "session/update", "params": {
        "sessionId": sid, "update": {"sessionUpdate": kind, **values}}})


for line in sys.stdin:
    m = json.loads(line)
    p = m.get("params", {})
    method = m.get("method")
    rid = m.get("id")
    if method == "initialize":
        # Like Claude ACP: a client that runs terminal logins learns the command to run.
        terminal_auth = (p.get("clientCapabilities", {}).get("_meta") or {}).get("terminal-auth") is True
        result(rid, {"protocolVersion": 1, "agentCapabilities": {"loadSession": True,
            "sessionCapabilities": {"list": {}, "close": {}}, "promptCapabilities": {"image": True}, "auth": {"status": {}, "logout": {}}},
            "authMethods": [{"id": "fake-login", "name": "Fake login", "type": "terminal", "args": ["--login"],
                             **({"_meta": {"terminal-auth": {"command": "echo", "args": ["fake-login-ok"], "label": "Fake"}}} if terminal_auth else {})}],
            "_meta": {"clientCapabilities": p.get("clientCapabilities")}})
    elif method == "auth/status":
        result(rid, {"state": "authenticated", "accounts": [{"label": "Claude Max", "active": True, "email": "me@example.com",
                     "_meta": {"claudeCode": {"kind": "account", "plan": "max"}}}]} if signed_in else {"state": "unauthenticated"})
    elif method == "auth/logout":
        signed_in = False
        result(rid, {})
    elif method == "session/list":
        result(rid, {"sessions": [{"sessionId": "saved-zed-session", "cwd": cwd, "title": "Saved Zed conversation", "updatedAt": "2026-01-02T03:04:05Z"},
            {"sessionId": "outside", "cwd": "/etc", "title": "Must not appear"}]})
    elif method == "session/new":
        sid = str(uuid.uuid4())
        result(rid, {"sessionId": sid, "configOptions": configs(sid), "modes": mode_state(sid),
                     "_meta": {"envModel": os.environ.get("ANTHROPIC_MODEL"), "bearer": bool(os.environ.get("ANTHROPIC_AUTH_TOKEN"))}})
        update(sid, "available_commands_update", availableCommands=[
            {"name": "usage", "description": "Show plan usage", "input": None},
            {"name": "review", "description": "Review   the\nchanges", "input": {"hint": "focus area"}},
            {"name": "fake-skill", "description": "A skill on disk"}])
    elif method == "session/close":
        closed.append(p["sessionId"])
        result(rid, {})
    elif method == "session/load" and p["sessionId"] == "held-elsewhere":
        emit({"jsonrpc": "2.0", "id": rid, "error": {"code": -32600, "message": "thread held-elsewhere already has an active writer"}})
    elif method == "session/load":
        if p["sessionId"] == "broken":
            update(p["sessionId"], "agent_message_chunk", content={"type": "text", "text": "partial"})
            emit({"jsonrpc": "2.0", "id": rid, "error": {"code": -1, "message": "load failed"}})
            continue
        if p["sessionId"] in closed:
            closed.remove(p["sessionId"])
        update(p["sessionId"], "user_message_chunk", content={"type": "text", "text": "previous question"})
        update(p["sessionId"], "agent_message_chunk", content={"type": "text", "text": "previous answer"})
        if p["sessionId"].startswith("ran-on-deep"):
            # Like Codex reopening a conversation on its config default instead of the model it ran on.
            update(p["sessionId"], "agent_message_chunk", content={"type": "text", "text":
                "Warning: This session was recorded with model `deep` but is resuming with `fast`. "
                "Consider switching back to `deep` as it may affect Codex performance.\n\n"})
        models.pop(p["sessionId"], None)
        modes.pop(p["sessionId"], None)
        result(rid, {"configOptions": configs(p["sessionId"]), "modes": mode_state(p["sessionId"])})
    elif method == "session/set_mode":
        modes[p["sessionId"]] = p["modeId"]
        result(rid, {})
    elif method == "session/set_config_option":
        if p.get("configId") != "test-model" or p.get("value") not in ["fast", "deep"]:
            emit({"jsonrpc": "2.0", "id": rid, "error": {"code": -1, "message": "invalid model"}})
        else:
            models[p["sessionId"]] = p["value"]
            result(rid, {"configOptions": configs(p["sessionId"])})
    elif method == "session/prompt":
        sid = p["sessionId"]
        if sid in closed:
            emit({"jsonrpc": "2.0", "id": rid, "error": {"code": -32002, "message": f"Session not found: {sid}"}})
            continue
        update(sid, "user_message_chunk", content=p["prompt"][0])
        if len(p["prompt"]) > 1:
            for block in p["prompt"][1:]:  # Echo attachments the way agents do, images with their data.
                update(sid, "user_message_chunk", content=block)
            update(sid, "agent_message_chunk", content={"type": "text", "text": "blocks:" + ",".join(b["type"] for b in p["prompt"])})
        text = p["prompt"][0].get("text", "")
        if text.startswith("background"):
            # Like Claude's run_in_background Bash: the turn ends at once, and when the task finishes the agent
            # answers in a turn of its own, closed by a usage report naming the task notification as its cause.
            meta = {"claudeCode": {"toolName": "Bash"}}
            update(sid, "tool_call", toolCallId="bg-1", _meta=meta, rawInput={}, status="pending")
            update(sid, "tool_call_update", toolCallId="bg-1", _meta=meta, rawInput={"command": "sleep", "run_in_background": True})
            update(sid, "tool_call_update", toolCallId="bg-1", _meta={"claudeCode": {"toolName": "Bash", "toolResponse": {"backgroundTaskId": "bfake"}}})
            update(sid, "tool_call_update", toolCallId="bg-1", _meta=meta, status="completed")
            update(sid, "agent_message_chunk", content={"type": "text", "text": "STARTED"})
            result(rid, {"stopReason": "end_turn"})

            def wake(sid=sid):
                if sid in closed:
                    return  # Closing the conversation killed the task with it.
                update(sid, "agent_message_chunk", content={"type": "text", "text": "WOKE"})
                update(sid, "usage_update", used=10, size=100, cost={"amount": 0.01, "currency": "USD"},
                       _meta={"_claude/origin": {"kind": "task-notification", "producer": "session-task", "runId": "r1"}})
            threading.Timer(float(text.split()[1]) if len(text.split()) > 1 else .3, wake).start()
            continue
        if text.startswith("ask"):
            # Shaped like Claude's AskUserQuestion form plus a Codex secret field.
            question_id = 2000 + len(waiting)
            waiting[question_id] = (rid, sid)
            emit({"jsonrpc": "2.0", "id": question_id, "method": "elicitation/create", "params": {
                "mode": "form", "sessionId": sid, "toolCallId": "ask-1", "message": "Which direction?",
                "requestedSchema": {"type": "object", "required": ["question_0"], "properties": {
                    "question_0": {"type": "array", "title": "Direction", "items": {"anyOf": [
                        {"const": "Fix bugs", "title": "Fix bugs"}, {"const": "New UX", "title": "New UX", "description": "Navigation"}]}},
                    "question_0_custom": {"type": "string", "title": "Other"},
                    "token": {"type": "string", "title": "Token", "_meta": {"codex": {"isSecret": True}}}}}}})
            if text == "ask-withdraw":
                emit({"jsonrpc": "2.0", "method": "$/cancel_request", "params": {"requestId": question_id}})
            continue
        permission_id = 1000 + len(waiting)
        waiting[permission_id] = (rid, sid)
        emit({"jsonrpc": "2.0", "id": permission_id, "method": "session/request_permission", "params": {
            "sessionId": sid, "toolCall": {"toolCallId": "test", "title": "Run a test command"}, "options": [
                {"optionId": "allow-once", "kind": "allow_once", "name": "Allow once"},
                {"optionId": "reject-once", "kind": "reject_once", "name": "Reject"}]}})
    elif method == "session/cancel":
        for key, (prompt_id, sid) in list(waiting.items()):
            if sid == p["sessionId"]:
                waiting.pop(key)
                result(prompt_id, {"stopReason": "cancelled"})
    elif method is None and rid in waiting and rid >= 2000:
        prompt_id, sid = waiting.pop(rid)
        answer = m.get("result") or {"errorCode": m.get("error", {}).get("code")}
        update(sid, "agent_message_chunk", content={"type": "text", "text": "answer=" + json.dumps(answer, sort_keys=True)})
        result(prompt_id, {"stopReason": "end_turn"})
    elif method is None and rid in waiting:
        prompt_id, sid = waiting.pop(rid)
        outcome = m.get("result", {}).get("outcome", {})
        if outcome.get("optionId") == "allow-once":
            update(sid, "agent_message_chunk", content={"type": "text", "text": "continued after approval"})
        result(prompt_id, {"stopReason": "end_turn", "usage": {"totalTokens": 900, "inputTokens": 850, "outputTokens": 50, "note": "dropped"}})
