#!/usr/bin/env python3
"""Cross-check the unified Agent interface and the original providers on a disposable AVD."""
import argparse
import json
import shlex
import subprocess
import uuid

parser = argparse.ArgumentParser()
parser.add_argument("--serial", required=True)
args = parser.parse_args()


def shell(*argv):
    return subprocess.check_output(["adb", "-s", args.serial, "shell", shlex.join(argv)], text=True).strip()


def call(method, params, authority="memory.open-access", *, accepted=True):
    line = shell("content", "call", "--uri", "content://org.agentos." + authority, "--method", method,
                 "--arg", json.dumps(params, separators=(",", ":")))
    response, _ = json.JSONDecoder().raw_decode(line.split("result=", 1)[1])
    assert response.get("ok") == accepted, (method, response.get("message"))
    if accepted:
        return response["result"]


def linked_notes(tag):
    note = entry = independent = None
    try:
        quote = "我出差订酒店时喜欢安静的房间，尽量远离电梯。"
        note = call("libraryWrite", dict(action="create", kind="note", title=tag, summary=quote + "\nOther details"))
        excerpt = dict(action="create", kind="memory", noteId=note["id"], noteRevision=note["revision"],
                       operationId=str(uuid.uuid4()), text=quote)
        call("libraryWrite", dict(excerpt, text="invented"), accepted=False)
        entry = call("libraryWrite", excerpt)
        assert call("libraryWrite", excerpt)["id"] == entry["id"]
        result = call("get", dict(id=entry["id"]))
        assert result["body"] == quote and result["source"] == "agent-note" and result["speaker"] == "reference"
        assert result["noteId"] == note["id"] and result["citationEligible"]
        unchanged = call("libraryWrite", dict(action="edit", kind="memory", id=entry["id"],
                                               revision=entry["revision"], text=" " + quote + " "))
        assert unchanged["revision"] == entry["revision"] and unchanged["noteId"] == note["id"]
        assert unchanged["source"] == "agent-note" and unchanged["allowUse"]
        print("PASS unchanged Agent edit preserves source, revision and permission")
        question = "帮我订一家出差时住的酒店，房间应该怎么选？"

        def supplied(prompt):
            return entry["id"] in {row["id"] for row in call("context", {"text": prompt})["items"]}

        assert supplied(question)
        assert not supplied("我今天应该带雨伞吗？")
        print("PASS immediate recall distinguishes a related hotel question from an unrelated question")
        note = call("updateNote", dict(id=note["id"], revision=note["revision"], title=tag,
                                      summary=tag + " trains leave at nine"), "notebook")
        call("get", dict(id=entry["id"]), accepted=False)
        assert not supplied(question)
        call("libraryWrite", excerpt, accepted=False)
        response = call("librarySearch", dict(query=tag))
        assert entry["id"] not in {row["id"] for row in response["memories"]}
        assert response["saved"][0]["id"] == note["id"]
        entry = None
        print("PASS linked excerpt, original revision, correction through the original provider and stale replay")
        updated = dict(excerpt, text=note["summary"], operationId=str(uuid.uuid4()), noteRevision=note["revision"])
        entry = call("libraryWrite", updated)
        independent = call("libraryWrite", dict(updated, operationId=str(uuid.uuid4()), text=tag))
        independent = call("libraryWrite", dict(action="edit", kind="memory", id=independent["id"],
                                               revision=independent["revision"], text=tag + " personal itinerary"))
        call("libraryWrite", dict(action="delete", kind="note", id=note["id"], revision=note["revision"]))
        note = None
        call("get", dict(id=entry["id"]), accepted=False)
        entry = None
        assert "noteId" not in call("get", dict(id=independent["id"]))
        print("PASS original deletion invalidates the linked excerpt and preserves independent corrections")
    finally:
        # Linked entries retire with their source. A corrected entry can outlive it.
        try:
            if independent:
                call("libraryWrite", dict(action="delete", kind="memory", id=independent["id"],
                                          revision=independent["revision"]))
        finally:
            if note:
                call("libraryWrite", dict(action="delete", kind="note", id=note["id"],
                                          revision=note["revision"]))
            if entry:
                call("get", dict(id=entry["id"]), accepted=False)


def main():
    if not args.serial.startswith("emulator-") or shell("getprop", "ro.hardware") != "ranchu":
        raise RuntimeError("Select an isolated Android emulator")
    tag = "Museum" + uuid.uuid4().hex[:8]
    linked_notes(tag)
    memory = note = None
    try:
        note = call("libraryWrite", dict(action="create", kind="note", title=tag, summary="Open in the morning"))
        assert call("get", {"id": note["id"]}, "notebook")["summary"] == "Open in the morning"
        body = dict(action="create", kind="memory", operationId=str(uuid.uuid4()), text=tag + " is on my itinerary")
        memory = call("libraryWrite", body)
        assert memory["source"] == "agent" and memory["allowUse"]
        assert call("libraryWrite", body)["id"] == memory["id"]
        response = call("librarySearch", {"query": tag})
        assert memory["id"] in {row["id"] for row in response["memories"]}
        assert note["id"] in {row["id"] for row in response["saved"]}
        print("PASS saved items and shared memories are distinguishable in a single search")

        edit = dict(kind="memory", action="edit", id=memory["id"], revision=memory["revision"], text=tag + " visit moved")
        memory = call("libraryWrite", edit)
        call("libraryWrite", edit, accepted=False)
        assert call("get", {"id": memory["id"]})["body"] == edit["text"]
        stale = dict(id=note["id"], kind="note", revision=note["revision"])
        note = call("updateNote", dict(id=note["id"], revision=note["revision"], title=tag,
                                      summary="Open after lunch", sourceUrl="https://example.org/visit"), "notebook")
        call("libraryWrite", dict(**stale, action="edit", title="stale"), accepted=False)
        call("libraryWrite", dict(**stale, action="delete"), accepted=False)
        note = call("libraryWrite", dict(kind="note", action="edit", id=note["id"],
                                        revision=note["revision"], title=tag + " hours"))
        assert note["summary"] == "Open after lunch" and note["sourceUrl"] == "https://example.org/visit"
        assert call("librarySearch", {"query": tag})["saved"][0]["summary"] == "Open after lunch"
        print("PASS note edit, memory edit, stale revision and stable IDs")

        call("explicitManage", dict(id=memory["id"], revision=memory["revision"], action="use", allowUse=False))
        revoked = memory["id"]
        memory = None
        call("libraryWrite", dict(kind="memory", action="delete", id=revoked, revision=3), accepted=False)
        scoped = call("librarySearch", {"query": tag})
        assert all(row["id"] != revoked for row in scoped["memories"])
        assert scoped["saved"][0]["id"] == note["id"]
        print("PASS private memory stays local and revocation leaves saved items intact")
    finally:
        if note:
            call("libraryWrite", dict(kind="note", action="delete", id=note["id"], revision=note["revision"]))
        if memory:
            call("libraryWrite", dict(kind="memory", action="delete", id=memory["id"], revision=memory["revision"]))


if __name__ == "__main__":
    main()
