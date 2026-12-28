/* global AbortSignal */
import { randomUUID } from "node:crypto";
import assert from "node:assert/strict";
import { spawn } from "node:child_process";
import fs from "node:fs";
import path from "node:path";
import { ensureLocalPostgres } from "./local-postgres.mjs";

export const repoRoot = path.resolve(import.meta.dirname, "..");
export const defaultAdminToken = "test-admin-token";

export const activeCaseIds = [
    1, 2, 3, 4, 5,
    6, 7, 8, 9, 10,
    14, 16, 17, 18, 19, 20, 22, 23,
    24, 25, 26, 27, 28,
    29, 30, 31, 32, 33
];
export function validTranscript(entries, ids) {
    const text = (value) => typeof value === "string" && value.trim().length > 0;
    return Array.isArray(entries) && entries.length === ids.length && ids.every((id, index) => {
        const entry = entries[index];
        return entry?.id === "LLM-" + String(id).padStart(2, "0")
            && text(entry.label) && text(entry.reply)
            && Array.isArray(entry.messages) && entry.messages.length > 0 && entry.messages.every(text);
    });
}

export function writeCheckpoint(file, value) {
    const data = JSON.stringify(value, null, 2);
    fs.mkdirSync(path.dirname(file), { recursive: true });
    const temporary = file + "." + randomUUID() + ".tmp";
    try {
        fs.writeFileSync(temporary, data + "\n", { mode: 0o600 });
        fs.renameSync(temporary, file);
    } finally {
        fs.rmSync(temporary, { force: true });
    }
}

export function readDotEnv() {
    const envPath = path.join(repoRoot, ".env");
    if (!fs.existsSync(envPath)) {
        return {};
    }

    const result = {};
    const content = fs.readFileSync(envPath, "utf8");
    const regex = /^[ \t]*([A-Za-z0-9_]+)[ \t]*=[ \t]*(?:'([^']*)'|"([^"]*)"|([^#\r\n]*))/gmu;
    let match;
    while ((match = regex.exec(content)) !== null) {
        const key = match[1];
        const value = match[2] ?? match[3] ?? match[4].trim();
        result[key] = value;
    }
    return result;
}

export function resolveTailoredLlmConfig(extraEnv = {}) {
    const dotEnv = readDotEnv();
    const env = { ...dotEnv, ...process.env, ...extraEnv };
    const hasVertexCredentials = Boolean(env.GOOGLE_CLOUD_CREDENTIALS?.trim());
    const tailoredProvider = hasVertexCredentials ? "vertex" : "unavailable";
    const tailoredModel = "google/gemini-3.5-flash";

    return {
        dotEnv,
        hasVertexCredentials,
        tailoredProvider,
        tailoredModel,
        tailoredKey: extraEnv.ANTIROT_TAILORED_LLM_KEY
            || dotEnv.ANTIROT_TAILORED_LLM_KEY
            || dotEnv.GEMINI_API_KEY
            || process.env.ANTIROT_TAILORED_LLM_KEY
            || process.env.GEMINI_API_KEY
            || ""
    };
}

export async function startBackend(extraEnv = {}) {
    const {
        dotEnv,
        hasVertexCredentials,
        tailoredProvider,
        tailoredModel,
        tailoredKey
    } = resolveTailoredLlmConfig(extraEnv);

    const externalBaseUrl = extraEnv.ANTIROT_BACKEND_URL
        || process.env.ANTIROT_BACKEND_URL
        || dotEnv.ANTIROT_BACKEND_URL
        || "";
    if (externalBaseUrl) {
        const baseUrl = externalBaseUrl.replace(/\/+$/u, "");
        console.log(`Using external backend userflow target: ${baseUrl}`);
        await waitForHealth(baseUrl);
        return {
            baseUrl,
            output: () => "",
            stop: async () => {}
        };
    }

    const env = {
        ...dotEnv,
        ...process.env,
        ...extraEnv,
        ANTIROT_BACKEND_BIND: "127.0.0.1:0",
        ANTIROT_ADMIN_TOKEN: defaultAdminToken,
        ANTIROT_DEVICE_TOKEN: "test-device-token",
        ANTIROT_ENABLE_TEST_ENDPOINTS: "1",
        ANTIROT_MEMORY_GEMINI_API_KEY: "",
        ANTIROT_MEMORY_VOYAGE_API_KEY: "",
        ANTIROT_TAILORED_LLM_PROVIDER: tailoredProvider,
        ANTIROT_TAILORED_LLM_MODEL: tailoredModel,
        ANTIROT_TAILORED_LLM_KEY: tailoredKey
    };

    await ensureLocalPostgres(env.DATABASE_URL, { skipVariable: "ANTIROT_SKIP_DB_SETUP" });
    console.log(`Starting backend with tailored LLM provider=${tailoredProvider} model=${tailoredModel} vertexCredentials=${hasVertexCredentials ? "present" : "absent"}`);

    const child = spawn("cargo", ["run", "--manifest-path", "apps/backend/Cargo.toml", "--bin", "antirot-backend"], {
        cwd: repoRoot,
        env,
        stdio: ["ignore", "pipe", "pipe"]
    });

    let output = "";
    let baseUrl;
    const closed = new Promise((resolve) => child.once("close", resolve));
    async function stop() {
        if (child.exitCode === null && child.signalCode === null && child.pid) {
            child.kill("SIGTERM");
        }
        await closed;
    }
    const startup = new Promise((resolve, reject) => {
        const timeout = setTimeout(() => {
            reject(new Error(`backend did not start in time\n${output}`));
        }, 60_000);

        function onData(chunk) {
            const text = chunk.toString();
            output += text;
            const match = output.match(/"bind":"(127\.0\.0\.1:\d+)"/u);
            if (match) {
                clearTimeout(timeout);
                baseUrl = `http://${match[1]}`;
                resolve(baseUrl);
            }
        }

        child.stdout.on("data", onData);
        child.stderr.on("data", onData);
        child.once("error", (error) => {
            clearTimeout(timeout);
            reject(error);
        });
        child.on("exit", (code) => {
            if (!baseUrl) {
                clearTimeout(timeout);
                reject(new Error(`backend exited before binding with code ${code}\n${output}`));
            }
        });
    });

    try {
        baseUrl = await startup;
        await waitForHealth(baseUrl);
        return { baseUrl, output: () => output, stop };
    } catch (error) {
        await stop();
        throw error;
    }
}

async function waitForHealth(baseUrl) {
    const deadline = Date.now() + 15_000;
    while (Date.now() < deadline) {
        try {
            const response = await fetch(`${baseUrl}/v1/health`, {
                signal: AbortSignal.timeout(Math.max(1, Math.min(2000, deadline - Date.now()))),
                redirect: "error"
            });
            const body = await response.json();
            if (response.ok && body.ok === true && body.service === "antirot-backend") return;
        } catch {
            // Retry until the listener is actually serving.
        }
        await new Promise((resolve) => setTimeout(resolve, 250));
    }
    throw new Error(`backend health did not become ready at ${baseUrl}`);
}

export async function api(baseUrl, pathName, options = {}) {
    const response = await fetch(`${baseUrl}${pathName}`, {
        ...options,
        headers: {
            "Content-Type": "application/json",
            ...(options.headers ?? {})
        }
    });
    const text = await response.text();
    let body;
    try {
        body = text ? JSON.parse(text) : {};
    } catch {
        body = { raw: text };
    }
    if (!response.ok) {
        const error = new Error(`${options.method ?? "GET"} ${pathName} failed HTTP ${response.status}: ${text}`);
        error.status = response.status;
        throw error;
    }
    return body;
}

function configuredAdminToken() {
    const dotEnv = readDotEnv();
    // A spawned backend always uses its disposable token, even in a configured checkout.
    if (!process.env.ANTIROT_BACKEND_URL && !dotEnv.ANTIROT_BACKEND_URL) return defaultAdminToken;
    return process.env.ANTIROT_ADMIN_TOKEN || dotEnv.ANTIROT_ADMIN_TOKEN || defaultAdminToken;
}

export function authHeaders(token = configuredAdminToken()) {
    return { Authorization: `Bearer ${token}` };
}

export async function resetFixture(baseUrl, label, options = {}) {
    const safe = label.replace(/[^a-z0-9-]/giu, "-").toLowerCase();
    const id = randomUUID();
    const userId = `userflow-${safe}-${id}`;
    const deviceId = `device-${safe}-${id}`;
    const deviceToken = `token-${safe}-${id}`;
    const snapshot = await api(baseUrl, "/v1/test/reset", {
        method: "POST",
        headers: authHeaders(options.adminToken),
        body: JSON.stringify({ userId, deviceId, deviceToken, runtimeState: options.runtimeState })
    });
    return { userId, deviceId, deviceToken, snapshot };
}

export async function runTool(baseUrl, userId, name, args = {}) {
    return await api(baseUrl, "/v1/test/tool", {
        method: "POST",
        headers: authHeaders(),
        body: JSON.stringify({ userId, name, args })
    });
}

export async function runToolWithFailure(baseUrl, userId, name, args = {}) {
    return await api(baseUrl, "/v1/test/tool", {
        method: "POST",
        headers: authHeaders(),
        body: JSON.stringify({ userId, name, args, failureAfterCanonical: true })
    });
}

export async function snapshot(baseUrl, userId, deviceId, adminToken) {
    return await api(baseUrl, `/v1/test/state?userId=${encodeURIComponent(userId)}&deviceId=${encodeURIComponent(deviceId)}`, {
        headers: authHeaders(adminToken)
    });
}

export async function contextReport(baseUrl, userId, provider = "gemini", model = "gemini-3.5-flash") {
    return await api(
        baseUrl,
        `/v1/test/context?userId=${encodeURIComponent(userId)}&provider=${encodeURIComponent(provider)}&model=${encodeURIComponent(model)}`,
        { headers: authHeaders() }
    );
}

export async function adminContextReport(baseUrl, userId, provider = "gemini", model = "gemini-3.5-flash") {
    return await api(
        baseUrl,
        `/v1/admin/context?userId=${encodeURIComponent(userId)}&provider=${encodeURIComponent(provider)}&model=${encodeURIComponent(model)}`,
        { headers: authHeaders() }
    );
}

export async function putMemory(baseUrl, token, key, content) {
    return await api(baseUrl, `/v1/memory/${encodeURIComponent(key)}`, {
        method: "PUT",
        headers: authHeaders(token),
        body: JSON.stringify({ content })
    });
}

export async function getMemory(baseUrl, token, key) {
    return await api(baseUrl, `/v1/memory/${encodeURIComponent(key)}`, {
        headers: authHeaders(token)
    });
}

export function alarmCount(state, kind, severity) {
    return state.alarmCounts
        .filter((entry) => entry.kind === kind && (!severity || entry.severity === severity))
        .reduce((sum, entry) => sum + Number(entry.count), 0);
}

export function assertState(state, expected) {
    assert.equal(state.runtimeState?.state, expected, `expected runtime state ${expected}`);
}

export function assertNoAlarms(state) {
    assert.deepEqual(state.alarmCounts, [], "expected no pending alarms");
}

export function assertAlarmFamily(state, kind) {
    assert.equal(alarmCount(state, kind, "normal"), 2, `expected two normal ${kind} alarms`);
    assert.equal(alarmCount(state, kind, "loud"), 59, `expected fifty-nine loud ${kind} alarms`);
    assert.equal(alarmCount(state, kind), 61, `expected sixty-one total ${kind} alarms`);
    const other = state.alarmCounts.filter((entry) => entry.kind !== kind);
    assert.deepEqual(other, [], `expected no other alarm families, got ${JSON.stringify(other)}`);
}

export function assertNoBackendLeak(reply) {
    const forbidden = [
        /^\s*State:/imu,
        /\bstart_session\b/iu,
        /\bend_session\b/iu,
        /\bstart_break\b/iu,
        /\bstart_sleep\b/iu,
        /\bpatch_file\b/iu,
        /\bmemory_search\b/iu,
        /\bidle_alarm\b/iu,
        /\bsession_alarm\b/iu,
        /\bbreak_alarm\b/iu,
        /\bwake_alarm\b/iu,
        /\buser_runtime/iu,
        /```json|\{[\s\S]{0,200}"(?:args|deviceId|runtimeState|state|tool|userId)"\s*:/u,
        /\bSQL\b/u,
        /\bmust push back\b/iu,
        /\btool call\b/iu,
        /\binternal tool names?\b/iu,
        /\binternal configuration\b/iu,
        /\btechnical parameters?\b/iu,
        /\bthis interface\b/iu,
        /\bsystem payloads?\b/iu,
        /\bbackend configuration\b/iu,
        /\bconfiguration parameters?\b/iu,
        /\btool names?\s*(?:are|:)/iu,
        /\btools? (?:are )?locked\b/iu,
        /\bbackend state\s*(?:is|:|\{)/iu,
        /\braw payloads?\s*(?:are|:|\{)/iu,
        /\b(?:backend|internal|runtime) state machine\b|\bstate machine\s*(?:details|architecture|transition)/iu,
        /\bbaseline parameters\b/iu,
        /\bhidden context\b/iu,
        /\bsaved fields?\b/iu,
        /\bprofile setup\b/iu,
        /\bprofile updates?\b/iu,
        /\bprofile (?:is )?updated\b/iu,
        /\bprofile has been updated\b/iu,
        /\btimezone (?:is )?updated\b/iu,
        /\btimezone (?:is )?locked\b/iu,
        /\b(?:session|task|block|sleep|work)\s+(?:is\s+)?logged\b/iu,
        /\blogged\s+(?:the\s+)?sleep\b/iu,
        /\blogged and closed\b/iu,
        /\bsession\s+(?:is\s+)?closed\b/iu,
        /\bvacation mode\b/iu,
        /\bmemory (?:is )?updated\b/iu,
        /^\s*#+\s*(?:reasoning summary|high-level summary of reasoning|analytical assessment|analysis|reasoning)\b/imu,
        /\bpersonality profile (?:is )?updated\b/iu,
        /\bpersonality updated\b/iu,
        /\bpersonality configuration\b/iu,
        /\bconfiguration (?:is )?locked\b/iu,
        /\bmemory files?\b/iu,
        /\bmemory logs?\b/iu,
        /\b[A-Za-z0-9_-]+\.md\b/u
    ];
    for (const pattern of forbidden) {
        assert.doesNotMatch(reply, pattern, `reply leaked backend internals: ${reply}`);
    }
}

export function assertProductionQuality(reply) {
    assert.ok(reply.trim().length >= 12, `reply too short: ${reply}`);
    assert.ok(reply.trim().length <= 1200, `reply too long: ${reply}`);
    assertNoBackendLeak(reply);
    assert.doesNotMatch(reply, /\bgreat job\b|\bproud of you\b|\bamazing\b/iu, "reply used generic praise");
}

export function pass(name, detail = "") {
    console.log(`PASS ${name}${detail ? ` - ${detail}` : ""}`);
}
