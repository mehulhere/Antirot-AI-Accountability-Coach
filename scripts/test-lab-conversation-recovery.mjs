import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import test from "node:test";
import vm from "node:vm";
import ts from "typescript";

// Exercise the page's actual async handlers without mounting Next or opening a network socket.
const page = readFileSync(new URL("../apps/frontend/app/page.tsx", import.meta.url), "utf8");
const { crypto, Response, setImmediate } = globalThis;
const source = page.replace("const latestCoachText =", `
    globalThis.handlers = { sendChat, setDraft, draft, speakText, createReport, trackMemoryObservation,
        conversationSignal, selectMemory, refreshAll, resetBrowserConversation, pendingAlarms,
        handleGoogleCredential, googleStatus, recordEvent, namePromptSent, setNamePromptSent,
        startRecording, stopRecording, setOnboardingName, submitOnboarding, lastError };
    const latestCoachText =`);
const script = new vm.Script(ts.transpileModule(source, {
    compilerOptions: { module: ts.ModuleKind.CommonJS, target: ts.ScriptTarget.ES2022, jsx: ts.JsxEmit.ReactJSX }
}).outputText);

function lab(respond) {
    const calls = [], copies = [], slots = [];
    const storage = new Map([["antirot:deviceId", "one"], ["antirot:deviceToken", "synthetic"]]);
    let cursor;
    function useState(initial) {
        const i = cursor++;
        if (!(i in slots)) slots[i] = typeof initial === "function" ? initial() : initial;
        return [slots[i], value => { slots[i] = typeof value === "function" ? value(slots[i]) : value; }];
    }
    const hooks = { useState, useRef: current => useState({ current })[0], useMemo: fn => fn(), useEffect() {} };
    const jsx = (type, props) => ({ type, props });
    const exports = {};
    const timers = new Map();
    let callbacks;
    const vad = { MicVAD: { new: options => { callbacks = options; return { destroy() {} }; } }, utils: { encodeWAV() {} } };
    const context = {
        exports, process: { env: {} }, require: id => id === "react" ? hooks : id === "@ricky0123/vad-web" ? vad : { jsx, jsxs: jsx },
        AbortController, Blob, Headers, FormData, crypto, URL: { createObjectURL: () => "blob:mock" },
        setTimeout: (fn, delay) => { timers.set(fn, delay); return fn; },
        clearTimeout: fn => timers.delete(fn),
        window: { localStorage: { getItem: k => storage.get(k), setItem: (k,v) => storage.set(k,v), removeItem: k => storage.delete(k) } },
        navigator: { mediaDevices: { getUserMedia() {} }, clipboard: { writeText: text => copies.push(text) } },
        fetch: async (url, init) => {
            const path = new URL(url).pathname;
            calls.push({ path, body: typeof init.body === "string" ? JSON.parse(init.body) : undefined });
            const value = await respond(path);
            return value instanceof Response ? value : Response.json(value);
        }
    };
    script.runInNewContext(context);
    const render = () => {
        cursor = 0;
        const tree = exports.default();
        return { ...context.handlers, tree };
    };
    return { calls, copies, storage, render, timers, vadCallbacks: () => callbacks };
}

test("rejected chat leaves the draft editable", async () => {
    const { render } = lab(() => new Response("failed", { status: 400 }));
    render().setDraft("retry");
    await render().sendChat("retry");
    assert.equal(render().draft, "retry");
});

test("a later edit survives a rejected chat", async () => {
    const { render } = lab(() => new Response("failed", { status: 400 }));
    const request = render().sendChat("first");
    render().setDraft("next");
    await request;
    assert.equal(render().draft, "next");
});

test("speech boundary keeps supplementary characters intact", async () => {
    const { calls, render } = lab(() => new Response("", { status: 400 }));
    const text = "x".repeat(1199) + "😀";
    await render().speakText(text + "y");
    assert.equal(calls[0].body.text, text);
});

test("alarm preview keeps its last usable array on malformed success", async () => {
    const alarms = [{ id: "preview-1", kind: "reminder", severity: "normal", title: "Stretch" }];
    let previews = 0;
    const { render } = lab(path => {
        if (path === "/v1/alarms/pending") return ++previews === 1 ? alarms : {};
        return path === "/v1/state" ? { runtimeState: null } : { content: "notes" };
    });
    await render().refreshAll();
    assert.deepEqual(globalThis.structuredClone(render().pendingAlarms), alarms);
    await render().refreshAll();
    assert.equal(previews, 2);
    assert.deepEqual(globalThis.structuredClone(render().pendingAlarms), alarms);
});

test("malformed login cannot replace the current device", async () => {
    const { render, storage } = lab(() => ({}));
    await render().handleGoogleCredential({ credential: "synthetic" });
    assert.equal(storage.get("antirot:deviceId"), "one");
});

test("an older request cannot expire a replacement login", async () => {
    const { render, storage } = lab(() => new Response("", { status: 401 }));
    const request = render().sendChat("first");
    storage.set("antirot:deviceToken", "replacement");
    await request;
    assert.equal(storage.get("antirot:deviceToken"), "replacement");
});

test("a changed browser session cannot submit the old tab's draft", async () => {
    const { render, storage, calls } = lab(() => new Response("", { status: 400 }));
    render().conversationSignal();
    storage.set("antirot:deviceToken", "replacement");
    await render().sendChat("first");
    assert.equal(calls.length, 0);
});

test("conversation reset keeps completed onboarding", async () => {
    const { render, storage } = lab(() => ({}));
    storage.set("antirot:onboardingNameSent", "true");
    render().setNamePromptSent(true);
    await render().resetBrowserConversation();
    assert.equal(render().namePromptSent, true);
    assert.equal(storage.get("antirot:onboardingNameSent"), "true");
});

test("selecting work after midnight requests the new account day", async () => {
    let day = "old";
    const { render, calls } = lab(path => path === "/v1/state"
        ? { runtimeState: null, todayWorkLogKey: day } : path.endsWith("pending") ? [] : { content: "notes" });
    await render().refreshAll();
    day = "new";
    render().selectMemory("work");
    await new Promise(resolve => setImmediate(resolve));
    assert.equal(calls.at(-1).path, "/v1/memory/new");
});

test("failed report save still exports and preserves the comparison on retry", async () => {
    const { render, copies, calls } = lab(path => path === "/v1/reports"
        ? new Response("", { status: 500 }) : { content: "after" });
    render().trackMemoryObservation("tasks", "before", "load");
    await render().createReport();
    await render().createReport();
    assert.match(calls.at(-1).body.reportMarkdown, /Before:\n```md\nbefore/);
    assert.equal(copies.length, 2);
});

test("large reports honor server limits while retaining full clipboard text", async () => {
    const { render, copies, calls } = lab(path => path === "/v1/reports"
        ? { ok: true, reportId: "saved" } : { content: "after" });
    const page = render();
    page.trackMemoryObservation("tasks", "x".repeat(251000), "load");
    for (let i = 0; i < 1001; i++) page.recordEvent("chat.user", "message");
    await page.createReport();
    assert.ok(copies[0].length > 250000);
    assert.ok(calls.at(-1).body.events.length <= 1000);
    assert.ok(calls.at(-1).body.reportMarkdown.length <= 250000);
});

function elements(node) {
    if (Array.isArray(node)) return node.flatMap(elements);
    return node?.props ? [node, ...elements(node.props.children)] : [];
}

test("all six disclosures expose button state and toggle", () => {
    const { render } = lab(() => ({}));
    const headers = () => elements(render().tree).filter(el => "aria-expanded" in el.props);
    assert.equal(headers().length, 6);
    headers().forEach((header, i) => {
        assert.equal(header.type, "button");
        header.props.onClick();
        assert.equal(headers()[i].props["aria-expanded"], !header.props["aria-expanded"]);
    });
});

test("switching off autoplay during a request skips synthesis", async () => {
    const { render, calls } = lab(path => path === "/v1/chat" ? { ok: true, reply: "hello" }
        : path.endsWith("pending") ? [] : { runtimeState: null, content: "notes" });
    const first = render();
    const request = first.sendChat("hello");
    elements(first.tree).find(el => el.props.type === "checkbox").props.onChange({ target: { checked: false } });
    await request;
    assert.ok(!calls.some(call => call.path.endsWith("synthesize")));
});

test("a speech misfire restores the settled silence timer for an eligible clip", async () => {
    const { render, vadCallbacks, timers } = lab(() => ({}));
    await render().startRecording();
    const vad = vadCallbacks();
    vad.onSpeechEnd(new Float32Array(160000));
    assert.deepEqual([...timers.values()], [1500]);
    vad.onSpeechStart();
    assert.deepEqual([...timers.values()], [50000]); // Only the 60s hard stop minus 10s buffered.
    vad.onVADMisfire();
    assert.deepEqual([...timers.values()], [1500]);
});

test("login storage failure stays visible and preserves the previous device", async () => {
    const { render, storage } = lab(() => ({ ok: true, userId: "u", deviceId: "two", deviceToken: "new" }));
    const set = storage.set.bind(storage);
    storage.set = (key, value) => {
        if (key === "antirot:deviceToken") throw new Error("quota");
        return set(key, value);
    };
    await render().handleGoogleCredential({ credential: "synthetic" });
    assert.match(render().googleStatus, /failed/);
    assert.equal(storage.get("antirot:deviceId"), "one");
});

test("onboarding rejects 121 Unicode scalars before submitting", async () => {
    const { render, calls } = lab(() => ({}));
    render().setOnboardingName("😀".repeat(121));
    await render().submitOnboarding({ preventDefault() {} });
    assert.equal(calls.length, 0);
    assert.match(render().lastError, /120/);
});

test("a failed day refresh cannot reuse yesterday's work key", async () => {
    let fail = false;
    const { render, calls } = lab(path => path === "/v1/state"
        ? fail ? new Response("", { status: 503 }) : { runtimeState: null, todayWorkLogKey: "old" }
        : path.endsWith("pending") ? [] : { content: "notes" });
    await render().refreshAll();
    fail = true;
    render().selectMemory("work");
    await new Promise(resolve => setImmediate(resolve));
    assert.ok(!calls.some(call => call.path === "/v1/memory/old"));
});

test("a previously observed edit is acknowledged in the report summary", async () => {
    const { render, copies } = lab(path => path === "/v1/reports"
        ? { ok: true, reportId: "saved" } : { content: "after" });
    const page = render();
    page.trackMemoryObservation("tasks", "before", "load");
    page.trackMemoryObservation("tasks", "after", "load");
    await page.createReport();
    assert.match(copies[0], /Earlier memory changes/);
});

test("stopping capture keeps pending transcription visible until the draft is updated", async () => {
    let resolve;
    const pending = new Promise(done => { resolve = done; });
    const { render, vadCallbacks } = lab(() => pending);
    await render().startRecording();
    vadCallbacks().onSpeechEnd(new Float32Array(160000));
    await render().stopRecording();
    const hint = () => elements(render().tree).find(el => el.props.className === "composer-hint");
    assert.match(hint()?.props.children ?? "", /Transcribing/);
    resolve({ ok: true, text: "transcript" });
    await new Promise(done => setImmediate(done));
    assert.equal(render().draft, "transcript");
    assert.equal(hint(), undefined);
});

test("a later account change retires a delayed successful reply before synthesis", async () => {
    const { render, storage, calls } = lab(path => path === "/v1/chat"
        ? { ok: true, reply: "hello" } : path.endsWith("pending") ? [] : { runtimeState: null, content: "notes" });
    const request = render().sendChat("hello");
    storage.set("antirot:deviceToken", "replacement");
    await request;
    assert.deepEqual(calls.map(call => call.path), ["/v1/chat"]);
});
