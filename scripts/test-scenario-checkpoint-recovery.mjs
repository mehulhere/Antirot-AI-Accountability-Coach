import assert from "node:assert/strict";
import fs from "node:fs";
import { test } from "node:test";
import { activeCaseIds, validTranscript, writeCheckpoint } from "./backend-userflow-test-lib.mjs";
import { applyChecks, loadRun, parseArgs, runMessages, validateMessage } from "./run-antirot-scenario.mjs";

test("scenario input rejects conflicting modes and invalid turns before setup", () => {
    assert.throws(() => parseArgs(["--continue", "a", "--report", "b"]));
    assert.throws(() => parseArgs(["--fresh", "--continue", "a"]));
    for (const value of [null, {}, " ", "x".repeat(12001)]) assert.throws(() => validateMessage(value));
    assert.equal(validateMessage("🌞".repeat(12000)).length, 24000);
    const turns = [{ reply: "ok", snapshot: { runtimeState: { state: "idle" } } }];
    assert.equal(applyChecks([{ turn: 1, contains: "ok", state: "working" }], turns)[0].ok, false);
});

test("userflow checkpoints require the ordered manifest and judge context", () => {
    const rows = activeCaseIds.map((id) => ({
        id: "LLM-" + String(id).padStart(2, "0"), messages: ["one"], label: "case", reply: "ok"
    }));
    assert.ok(validTranscript(rows, activeCaseIds));
    assert.equal(validTranscript([rows[1], rows[0], ...rows.slice(2)], activeCaseIds), false);
    for (const bad of [rows[1], { ...rows[0], messages: [] }, { ...rows[0], reply: null }]) {
        assert.equal(validTranscript([bad, ...rows.slice(1)], activeCaseIds), false);
    }
    assert.equal(validTranscript(rows.slice(1), activeCaseIds), false);
});

test("ambiguous chat and failed snapshot resume without repeating completed turns", async (t) => {
    const files = new Map();
    const args = { runsDir: "/synthetic path" };
    const file = args.runsDir + "/sample.json";
    const run = {
        id: "sample", turns: [], baseUrl: "https://example.invalid", runsDir: "/old",
        deviceToken: "", userId: "sample", deviceId: "example"
    };
    const requests = [];
    let snapshots = 0;
    t.mock.method(console, "log", () => {});
    t.mock.method(fs, "mkdirSync", () => {});
    t.mock.method(fs, "writeFileSync", (key, value) => files.set(key, value));
    t.mock.method(fs, "renameSync", (from, to) => files.set(to, files.get(from)));
    t.mock.method(fs, "rmSync", (key) => files.delete(key));
    t.mock.method(fs, "readFileSync", (key) => files.get(key));
    t.mock.method(fs, "existsSync", (key) => files.has(key));
    t.mock.method(globalThis, "fetch", async (url, options) => {
        let payload = {};
        if (url.endsWith("/chat")) {
            const body = JSON.parse(options.body);
            assert.equal(JSON.parse(files.get(file)).pending.requestId, body.requestId);
            requests.push(body.requestId);
            if (requests.length === 2) throw new Error("connection lost");
            payload = { reply: "received" };
        } else if (url.includes("/test/state")) {
            if (++snapshots === 2) throw new Error("state unavailable");
            payload = { runtimeState: { state: "idle" } };
        }
        return { ok: true, text: () => JSON.stringify(payload) };
    });
    const resume = () => loadRun(args.runsDir, run.id);
    await assert.rejects(runMessages(args, run, ["first", "second"], ""), /connection lost/u);
    assert.equal(resume().turns.length, 1);
    assert.equal(resume().runsDir, args.runsDir);
    await assert.rejects(runMessages(args, resume(), ["different"], ""), /pending/u);
    await assert.rejects(runMessages(args, resume(), ["second"], ""), /state unavailable/u);
    await runMessages(args, resume(), ["second"], "");
    assert.equal(requests.length, 3);
    assert.equal(requests[1], requests[2]);
    assert.notEqual(requests[0], requests[1]);
    assert.deepEqual(resume().turns.map((turn) => turn.user), ["first", "second"]);
    assert.equal(resume().pending, undefined);
    assert.match(files.get(args.runsDir + "/sample.md"), /--base-url 'https:\/\/example\.invalid'/u);
    assert.match(files.get(args.runsDir + "/sample.md"), /--runs-dir '\/synthetic path'/u);
    t.mock.method(fs, "renameSync", () => { throw new Error("interrupted"); });
    assert.throws(() => writeCheckpoint(file, {}), /interrupted/u);
    assert.equal(resume().turns.length, 2);
});
