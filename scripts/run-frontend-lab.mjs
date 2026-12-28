#!/usr/bin/env node

import { spawn } from "node:child_process";
import fs from "node:fs";
import path from "node:path";
import { fileURLToPath } from "node:url";
import { ensureLocalPostgres, isLocalHost } from "./local-postgres.mjs";

const repoRoot = path.resolve(path.dirname(fileURLToPath(import.meta.url)), "..");
const mode = process.argv[2] ?? "dev";
if (mode !== "dev" && mode !== "build") throw new Error("Expected dev or build");
const frontendDir = path.join(repoRoot, "apps", "frontend");
const environment = mode === "dev" ? "development" : "production";
const backendUrl = process.env.NEXT_PUBLIC_ANTIROT_BACKEND_URL
    ?? [`.env.${environment}.local`, ".env.local", `.env.${environment}`, ".env"]
        .map((file) => readDotEnv(path.join(frontendDir, file)).NEXT_PUBLIC_ANTIROT_BACKEND_URL)
        .find((value) => value !== undefined)
    ?? "https://api.antirot.org";
const port = process.env.PORT || "3000";

function readDotEnv(filePath) {
    if (!fs.existsSync(filePath)) {
        return {};
    }
    const env = {};
    for (const rawLine of fs.readFileSync(filePath, "utf8").split(/\r?\n/)) {
        const line = rawLine.trim();
        if (!line || line.startsWith("#")) {
            continue;
        }
        const index = line.indexOf("=");
        if (index === -1) {
            continue;
        }
        const key = line.slice(0, index).trim();
        let value = line.slice(index + 1).trim();
        if (
            (value.startsWith("\"") && value.endsWith("\"")) ||
            (value.startsWith("'") && value.endsWith("'"))
        ) {
            value = value.slice(1, -1);
        }
        env[key] = value;
    }
    return env;
}

function shouldEnsureLocalPostgres() {
    if (process.env.ANTIROT_FRONTEND_FORCE_DB_SETUP === "1") {
        return true;
    }
    try {
        return isLocalHost(new URL(backendUrl).hostname);
    } catch {
        return false;
    }
}

const localEnv = readDotEnv(path.join(repoRoot, ".env"));
const backendEnv = readDotEnv(path.join(repoRoot, "apps", "backend", ".env"));
if (mode === "dev" && shouldEnsureLocalPostgres()) {
    await ensureLocalPostgres(process.env.DATABASE_URL || localEnv.DATABASE_URL || backendEnv.DATABASE_URL, {
        skipVariable: "ANTIROT_FRONTEND_SKIP_DB_SETUP",
        verbose: true
    });
}
const googleWebClientId =
    process.env.NEXT_PUBLIC_GOOGLE_WEB_CLIENT_ID ||
    process.env.GOOGLE_WEB_CLIENT_ID ||
    localEnv.NEXT_PUBLIC_GOOGLE_WEB_CLIENT_ID ||
    localEnv.GOOGLE_WEB_CLIENT_ID ||
    backendEnv.NEXT_PUBLIC_GOOGLE_WEB_CLIENT_ID ||
    backendEnv.GOOGLE_WEB_CLIENT_ID ||
    "";

const nextEnv = {
    ...process.env,
    NEXT_PUBLIC_GOOGLE_WEB_CLIENT_ID: googleWebClientId
};
console.log(`Antirot Lab backend: ${backendUrl}`);
console.log("Antirot Lab auth source: Google sign-in");

const nextArgs = mode === "build"
    ? ["next", "build"]
    : ["next", "dev", "-H", "127.0.0.1", "-p", port];
const child = spawn("npx", nextArgs, {
    cwd: frontendDir,
    env: nextEnv,
    stdio: "inherit"
});

child.on("exit", (code, signal) => {
    if (signal) {
        process.kill(process.pid, signal);
    }
    process.exit(code ?? 1);
});
