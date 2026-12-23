"""Incremental conversation projection. Raw ACP events remain the source of truth."""
from __future__ import annotations

import json
import re


# --- Steps: what the phone's status toast shows instead of raw tool logs ----------------------
# A step is the agent's own narration (a plan entry in progress, the first sentence of an
# in-between message) or, without one, a run of tool calls of the same ACP kind. Tool input and
# output never reach a step; only counts and file names do.
TOOL_VERBS = {"read": "읽기", "edit": "수정", "delete": "삭제", "move": "이동", "search": "검색",
              "execute": "명령 실행", "fetch": "웹 조회", "think": "하위 작업", "switch_mode": "모드 전환"}
TOOL_SHORT = {"read": "읽기", "edit": "수정", "delete": "삭제", "move": "이동", "search": "검색",
              "execute": "명령", "fetch": "웹", "think": "하위 작업"}
FILE_KINDS = ("read", "edit", "delete", "move")
STEP_LABEL = 48


def first_sentence(text: str, limit: int = STEP_LABEL) -> str:
    """First sentence of Markdown prose, without heading/list/emphasis marks."""
    for line in (text or "").splitlines():
        line = re.sub(r"^(?:[\s#>*\-+`|]+|\d+[.)]\s+)+", "", line).replace("**", "").replace("`", "").strip()
        if line:
            line = re.split(r"(?<=[.!?。])\s", line, maxsplit=1)[0]
            return line if len(line) <= limit else line[:limit - 1].rstrip() + "…"
    return ""


def tool_label(kind: str, count: int, paths) -> str:
    verb = TOOL_VERBS.get(kind, "도구 실행")
    names = sorted({str(p).rstrip("/").rsplit("/", 1)[-1] for p in paths or ()} - {""})
    if kind in FILE_KINDS and names:
        return f"{verb} · {names[0]}" if len(names) == 1 else f"파일 {len(names)}개 {verb}"
    return verb if count <= 1 else f"{verb} {count}회"


def step_view(turn, i):
    step, last = turn["steps"][i], i == len(turn["steps"]) - 1
    if step["source"] == "tool":
        label = tool_label(step["kind"], step["tools"].get(step["kind"], 0), step["paths"].get(step["kind"]))
        detail = []
    else:
        label = first_sentence(step["text"]) or ("계획 진행" if step["source"] == "plan" else "답변 작성")
        detail = [f"{TOOL_SHORT.get(k, '도구')} {n}" for k, n in step["tools"].items()]
    if step["failed"]:
        detail.append(f"실패 {step['failed']}")
    if not last:
        state = "done"
    elif turn.get("error"):
        state = "failed"
    else:
        state = "done" if turn["complete"] else "running"
    view = {"i": i, "label": label, "text": step["text"][:600], "detail": " · ".join(detail), "source": step["source"], "state": state, "at": step["at"]}
    return view


USAGE_FIELDS = {"totalTokens": "total", "inputTokens": "input", "outputTokens": "output",
                "cachedReadTokens": "cachedRead", "cachedWriteTokens": "cachedWrite"}


def prompt_usage(result):
    """Keep only nonnegative token counts reported by the agent for this prompt."""
    usage = result.get("usage") if isinstance(result, dict) else None
    if not isinstance(usage, dict) or type(usage.get("totalTokens")) is not int or usage["totalTokens"] < 0:
        return None
    return {key: usage[key] for key in USAGE_FIELDS if type(usage.get(key)) is int and usage[key] >= 0}


def turn_tokens(turn):
    """Context occupancy is not usage: show only agent-reported prompt totals."""
    usage = turn.get("usage")
    if usage is None:
        return None
    return {"total": usage["totalTokens"], "output": usage.get("outputTokens"), "exact": True,
            **{name: usage[key] for key, name in USAGE_FIELDS.items()
               if key not in {"totalTokens", "outputTokens"} and key in usage}}


def turn_report(turn):
    """Rule-based result of a finished turn: no extra model call."""
    if not (turn["complete"] or turn.get("error")):
        return None
    tools, edited, failed = {}, set(), 0
    for step in turn["steps"]:
        for kind, n in step["tools"].items():
            tools[kind] = tools.get(kind, 0) + n
        edited |= step["paths"].get("edit", set())
        failed += step["failed"]
    started, ended = turn.get("started"), turn.get("ended")
    return {"seconds": round(ended - started, 1) if started and ended else None,
            "edited": len(edited) or tools.get("edit", 0), "commands": tools.get("execute", 0),
            "tools": sum(tools.values()), "failed": failed,
            "stop": "error" if turn.get("error") else turn.get("stopReason", "end_turn")}


class Conversation:
    def __init__(self):
        self.turns: list[dict] = []
        self.cursor = 0
        self.role = ""
        self.echo = ""
        self.echo_offset = 0
        self.usage = None
        self.compaction = None

    def new_turn(self, event):
        turn = {"id": event["id"], "user": "", "answer": "", "activity": [], "tools": {},
                "blocks": [], "files": set(), "updated": event["id"], "complete": False,
                "steps": [], "tool_steps": {}, "plan": None, "started": event.get("created"), "ended": None,
                "usage": None}
        self.turns.append(turn)
        self.role = ""
        return turn

    def apply(self, event):
        eid, kind, p = event["id"], event["kind"], event["payload"]
        if eid <= self.cursor:
            return
        self.cursor = eid
        if kind == "usage_update":
            used, size = p.get("used"), p.get("size")
            if (type(used) is int and type(size) is int and used >= 0 and size > 0):
                self.usage = {"used": used, "size": size, "updated": event.get("created")}
            return
        if kind == "compaction_update":
            if p.get("status") in {"in_progress", "completed", "failed", "cancelled"}:
                self.compaction = {"status": p["status"], "id": str(p.get("compactionId", ""))}
            return
        if kind in {"compaction_summary_chunk", "available_commands_update", "config_option_update", "config_options_update", "current_mode_update", "session_info_update"}:
            return
        if kind == "submitted":
            turn = self.new_turn(event)
            turn["user"] = p.get("text", "")
            turn["attachments"] = p.get("attachments", [])
            self.echo, self.echo_offset = turn["user"], 0
            self.role = "user"
            return
        if kind == "user_message_chunk":
            text = p.get("content", {}).get("text", "")
            if self.echo and self.echo.startswith(text, self.echo_offset):
                self.echo_offset += len(text)
                return
            if not self.turns or self.role != "user":
                turn = self.new_turn(event)
            else:
                turn = self.turns[-1]
            turn["user"] += text
            turn["updated"] = eid
            self.role = "user"
            return
        if not self.turns:
            self.new_turn(event)
        turn = self.turns[-1]
        turn["updated"] = eid
        if kind == "agent_message_chunk":
            self.echo = ""
            text = p.get("content", {}).get("text", "")
            if self.role != "assistant" or not turn["blocks"]:
                if turn["blocks"]:
                    turn["activity"].append({"id": "message-" + str(eid), "kind": "progress", "title": "중간 응답", "text": turn["blocks"][-1]})
                turn["blocks"].append("")
                self.open_step(turn, "message")
            # Only the first sentence becomes the label; the rest of a long answer is not kept here.
            step = turn["steps"][-1]
            if step["source"] == "message" and len(step["text"]) < 400:
                step["text"] += text
            turn["blocks"][-1] += text
            turn["answer"] = turn["blocks"][-1]
            self.role = "assistant"
        elif kind == "agent_thought_chunk":
            text = p.get("content", {}).get("text", "")
            if self.role == "thought" and turn["activity"] and turn["activity"][-1]["kind"] == "thought":
                turn["activity"][-1]["text"] += text
            else:
                turn["activity"].append({"id": str(eid), "kind": "thought", "title": "생각 기록", "text": text})
            self.role = "thought"
        elif kind in {"tool_call", "tool_call_update"}:
            tool_id = p.get("toolCallId", str(eid))
            item = turn["tools"].get(tool_id)
            if item is None:
                item = {"id": tool_id, "kind": "tool", "title": "도구 실행", "status": "pending"}
                turn["tools"][tool_id] = item
                turn["activity"].append(item)
                self.place_tool(turn, tool_id, p.get("kind") or "other")
            before = item.get("status")
            for key in ("title", "status", "kind", "content", "rawInput", "rawOutput", "locations"):
                if key in p:
                    item["toolKind" if key == "kind" else key] = p[key]
            paths = [location["path"] for location in p.get("locations", []) if location.get("path")]
            raw = p.get("rawInput")
            if isinstance(raw, dict):
                paths += [raw[key] for key in ("file_path", "path") if isinstance(raw.get(key), str)]
            turn["files"].update(paths)
            step = turn["steps"][turn["tool_steps"][tool_id]]
            step["paths"].setdefault(item.get("toolKind") or "other", set()).update(paths)
            if item.get("status") == "failed" and before != "failed":
                step["failed"] += 1
            self.role = "tool"
        elif kind == "plan":
            entries = [e for e in p.get("entries", []) if isinstance(e, dict)]
            turn["activity"].append({"id": str(eid), "kind": "plan", "title": "작업 계획", "entries": entries})
            turn["plan"] = {"done": sum(e.get("status") == "completed" for e in entries), "total": len(entries)} if entries else None
            # Agents resend the whole plan on every change; a step starts when the entry in progress changes.
            current = next((e.get("content", "") for e in entries if e.get("status") == "in_progress"), "")
            previous = next((s["text"] for s in reversed(turn["steps"]) if s["source"] == "plan"), None)
            if current and current != previous:
                self.open_step(turn, "plan", text=current, at=str(eid))
            self.role = "plan"
        elif kind == "turn_complete":
            turn["complete"] = True
            turn["stopReason"] = p.get("stopReason", "end_turn")
            turn["ended"] = event.get("created")
            turn["usage"] = prompt_usage(p)
        elif kind == "permission":
            turn["activity"].append({"id": p["id"], "kind": "approval", "title": p.get("toolCall", {}).get("title", "실행 승인"), "status": "pending", "text": "실행 승인 대기"})
        elif kind == "question":
            turn["activity"].append({"id": p["id"], "kind": "question", "title": p.get("message") or "에이전트의 질문", "status": "pending", "text": "답변 대기"})
        elif kind in {"permission_resolved", "question_resolved"}:
            for item in turn["activity"]:
                if item["id"] == p["id"]:
                    item["status"] = "failed" if p.get("withdrawn") else "completed"
                    item["text"] = p.get("summary") or "승인 요청 처리됨"
        elif kind == "error":
            turn["error"] = p.get("message", "실행 오류")
            turn["ended"] = event.get("created")

    def open_step(self, turn, source, text="", kind="", at=None):
        step = {"source": source, "text": text, "kind": kind, "tools": {}, "paths": {}, "failed": 0, "at": at}
        turn["steps"].append(step)
        return step

    def place_tool(self, turn, tool_id, kind):
        """Tools join the narration they follow; bare tools group by kind."""
        step = turn["steps"][-1] if turn["steps"] else None
        if step is None or (step["source"] == "tool" and step["kind"] != kind):
            step = self.open_step(turn, "tool", kind=kind, at=tool_id)
        step["at"] = step["at"] or tool_id
        step["tools"][kind] = step["tools"].get(kind, 0) + 1
        turn["tool_steps"][tool_id] = len(turn["steps"]) - 1

    @staticmethod
    def summary(t, palette_limit=24):
        steps = t.get("steps", [])
        # Tool details belong in the activity thread. A completed answer is already in the
        # chat, so only its earlier narrations belong on the wheel.
        narration = [i for i, step in enumerate(steps) if step["source"] in {"message", "plan"}]
        if t["complete"] and t["answer"] and narration and steps[narration[-1]]["source"] == "message":
            narration.pop()
        thought = next((x for x in reversed(t["activity"]) if x["kind"] == "thought"), None)
        return {"id": t["id"], "user": t["user"], "answer": t["answer"], "updated": t["updated"],
                "activityCount": len(t["activity"]), "toolCount": len(t["tools"]),
                "files": sorted(t["files"]), "error": t.get("error"), "complete": t["complete"],
                "attachments": [a.get("name", "") for a in t.get("attachments", [])],
                "attachmentPaths": [a.get("path", "") for a in t.get("attachments", [])],
                "stepCount": len(steps), "step": step_view(t, len(steps) - 1) if steps else None,
                "plan": t.get("plan"), "report": turn_report(t), "tokens": turn_tokens(t),
                "palette": [step_view(t, i) for i in narration[-palette_limit:]], "paletteCount": len(narration),
                "thought": thought["text"][-700:] if thought else "", "thoughtAt": thought["id"] if thought else None}

    def turn(self, tid):
        turn = next((t for t in self.turns if t["id"] == tid), None)
        if turn is None:
            raise ValueError("작업 기록을 찾을 수 없습니다.")
        return turn

    def steps(self, tid):
        turn = self.turn(tid)
        return {"turnId": tid, "steps": [step_view(turn, i) for i in range(max(0, len(turn["steps"]) - 200), len(turn["steps"]))],
                "palette": self.summary(turn, palette_limit=200)["palette"]}

    def page(self, *, before=0, after=0):
        eligible = [t for t in self.turns if not before or t["id"] < before]
        if after:
            chosen = [t for t in eligible if t["updated"] > after]
        else:
            chosen = eligible[-20:]
        return {"turns": [self.summary(t) for t in chosen], "cursor": self.cursor,
                "hasMore": bool(chosen and eligible[0]["id"] < chosen[0]["id"]),
                "before": chosen[0]["id"] if chosen else before}

    def activity(self, tid):
        turn = self.turn(tid)
        # Output details are fetched only when the user opens this thread.
        return {"turn": self.summary(turn), "activity": turn["activity"]}


def config_options(native):
    """ACP session settings. Older agents' model and mode fields appear as `__` pseudo options."""
    options = list(native.get("configOptions") or [])
    if not options:
        models = native.get("models") or {}
        available = models.get("availableModels") or []
        if available:
            options.append({"id": "__legacy_model", "name": "모델", "category": "model", "type": "select",
                            "currentValue": models.get("currentModelId", ""), "options": [
                                {"value": x["modelId"], "name": x.get("name", x["modelId"]), "description": x.get("description")}
                                for x in available]})
    modes = native.get("modes") or {}
    if modes.get("availableModes") and not any(o.get("category") == "mode" for o in options):
        options.append({"id": "__mode", "name": "모드", "category": "mode", "type": "select",
                        "currentValue": modes.get("currentModeId", ""), "options": [
                            {"value": x["id"], "name": x.get("name", x["id"]), "description": x.get("description")}
                            for x in modes["availableModes"]]})
    return options


def leaf_options(items):
    """The choices of a config option, with groups flattened."""
    for item in items:
        if "options" in item:
            yield from leaf_options(item["options"])
        else:
            yield item


def option_values(option) -> set:
    """Selectable values of a config option, including grouped choices."""
    if option.get("type") == "boolean":
        return {True, False, "true", "false"}
    return {item["value"] for item in leaf_options(option.get("options", [])) if "value" in item}


def model_label(options):
    for option in options:
        if option.get("category") == "model" or "model" in option.get("id", "").lower():
            value = option.get("currentValue", "")
            name = next((item.get("name", value) for item in leaf_options(option.get("options", [])) if item.get("value") == value), None)
            return name or str(value)
    return ""


def activity_text(item):
    chunks = []
    if item.get("text"):
        chunks.append(item["text"])
    for content in item.get("content", []):
        value = content.get("content", content) if isinstance(content, dict) else {}
        if value.get("text"):
            chunks.append(value["text"])
    for key in ("rawInput", "rawOutput"):
        if item.get(key) is not None:
            chunks.append(json.dumps(item[key], ensure_ascii=False, indent=2))
    if item.get("entries"):
        chunks.extend(x.get("content", "") for x in item["entries"])
    return "\n\n".join(chunks)[:200000]


def activity_list(items, lazy=False):
    """A turn's thread for the phone. Sent whole, a 591-item Claude turn came to 7.9 MB, over the phone's 4M-character
    line limit, so its thread never opened. A `lazy` list (newer phones) carries only each item's text length;
    the phone fetches an item's text with sessions.activityItem when it is opened."""
    rows = []
    for x in items:
        text = activity_text(x)
        row = {"id": x["id"], "kind": x["kind"], "title": x.get("title", ""), "status": x.get("status", "")}
        if lazy:
            row["textLength"] = len(text)
        else:
            row["text"] = text
        rows.append(row)
    return rows


# --- Agent questions (ACP form elicitation) -------------------------------------------------
# Claude's AskUserQuestion and Codex's request_user_input arrive as `elicitation/create` with a
# restricted JSON Schema. The phone gets a flat list of fields; answers are checked against it.

def _choices(titled, values, names) -> list[dict]:
    if isinstance(titled, list):
        return [{"value": str(o["const"]), "label": str(o.get("title") or o["const"]), "description": str(o.get("description") or "")}
                for o in titled if isinstance(o, dict) and "const" in o]
    values = values if isinstance(values, list) else []
    names = names if isinstance(names, list) and len(names) == len(values) else values
    return [{"value": str(v), "label": str(n), "description": ""} for v, n in zip(values, names)]


def question_fields(schema) -> list[dict]:
    """Fields of an elicitation form. Property types the phone cannot edit are left out."""
    schema = schema if isinstance(schema, dict) else {}
    required = set(schema.get("required") or [])
    fields = []
    for key, prop in (schema.get("properties") or {}).items():
        if not isinstance(prop, dict):
            continue
        meta = prop.get("_meta")
        field = {"id": str(key), "title": str(prop.get("title") or ""), "description": str(prop.get("description") or ""),
                 "required": key in required,
                 # Codex marks password-like questions; their answers are never written to the history.
                 "secret": isinstance(meta, dict) and any(isinstance(v, dict) and v.get("isSecret") is True for v in meta.values())}
        kind = prop.get("type")
        if kind == "string" and (prop.get("oneOf") or prop.get("enum")):
            field.update(type="choice", options=_choices(prop.get("oneOf"), prop.get("enum"), prop.get("enumNames")))
        elif kind == "array":
            items = prop.get("items") if isinstance(prop.get("items"), dict) else {}
            field.update(type="multi", options=_choices(items.get("anyOf") or items.get("oneOf"), items.get("enum"), items.get("enumNames")),
                         min=prop.get("minItems"), max=prop.get("maxItems"))
        elif kind == "string":
            field.update(type="text", maxLength=prop.get("maxLength"))
        elif kind in ("boolean", "number", "integer"):
            field.update(type=kind, min=prop.get("minimum"), max=prop.get("maximum"))
        else:
            continue
        if "default" in prop:
            field["default"] = prop["default"]
        fields.append(field)
    return fields


def question_answer(fields: list[dict], content) -> dict:
    """Validate the phone's answers; raises ValueError with a message for the user."""
    if not isinstance(content, dict):
        raise ValueError("답변 형식이 올바르지 않습니다.")
    known = {f["id"]: f for f in fields}
    answer = {}
    for key, value in content.items():
        field = known.get(key)
        if field is None:
            raise ValueError("알 수 없는 질문 항목입니다.")
        if value is None or value == "" or value == []:
            continue
        kind, title = field["type"], field["title"] or key
        allowed = {o["value"] for o in field.get("options", [])}
        if kind == "choice" and not (isinstance(value, str) and value in allowed):
            raise ValueError(f"{title}: 보기 중에서 골라 주세요.")
        if kind == "multi":
            if not isinstance(value, list) or not all(isinstance(v, str) and v in allowed for v in value):
                raise ValueError(f"{title}: 보기 중에서 골라 주세요.")
            value = list(dict.fromkeys(value))
            if field.get("min") is not None and len(value) < field["min"] or field.get("max") is not None and len(value) > field["max"]:
                raise ValueError(f"{title}: 고를 수 있는 개수를 확인해 주세요.")
        if kind == "text" and not (isinstance(value, str) and len(value) <= (field.get("maxLength") or 20000)):
            raise ValueError(f"{title}: 글자 수를 확인해 주세요.")
        if kind == "boolean" and not isinstance(value, bool):
            raise ValueError(f"{title}: 예 또는 아니요로 답해 주세요.")
        if kind in ("number", "integer"):
            try:
                number = float(value) if not isinstance(value, bool) else None
            except (TypeError, ValueError):
                number = None
            if number is None or (kind == "integer" and not number.is_integer()):
                raise ValueError(f"{title}: {'정수' if kind == 'integer' else '숫자'}를 입력해 주세요.")
            if field.get("min") is not None and number < field["min"] or field.get("max") is not None and number > field["max"]:
                raise ValueError(f"{title}: 허용 범위를 확인해 주세요.")
            value = int(number) if kind == "integer" else number
        answer[key] = value
    missing = [f["title"] or f["id"] for f in fields if f["required"] and f["id"] not in answer]
    if missing:
        raise ValueError("필수 항목에 답해 주세요: " + ", ".join(missing))
    return answer


def answer_summary(fields: list[dict], answer: dict) -> str:
    lines = []
    for field in fields:
        if field["id"] not in answer:
            continue
        value = answer[field["id"]]
        labels = {o["value"]: o["label"] for o in field.get("options", [])}
        if field.get("secret"):
            text = "(비공개)"
        elif isinstance(value, list):
            text = ", ".join(labels.get(v, v) for v in value)
        elif isinstance(value, bool):
            text = "예" if value else "아니요"
        else:
            text = labels.get(value, str(value))
        lines.append(f"{field['title']}: {text}" if field["title"] else text)
    return "\n".join(lines) or "답변함"
