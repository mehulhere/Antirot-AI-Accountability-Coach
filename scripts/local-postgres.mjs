import { spawnSync } from "node:child_process";
import net from "node:net";
import { setTimeout as delay } from "node:timers/promises";

const repoRoot = new URL("../", import.meta.url);
const postgresContainerName = "antirot-postgres";

export function isLocalHost(hostname) {
    return hostname === "localhost" || hostname === "127.0.0.1" || hostname === "::1" || hostname === "[::1]";
}

function commandSucceeds(command, args) {
    return spawnSync(command, args, { cwd: repoRoot, stdio: "ignore" }).status === 0;
}

function canConnectTcp(host, targetPort) {
    return new Promise((resolve) => {
        const socket = net.createConnection({ host, port: targetPort });
        const done = (ok) => {
            socket.removeAllListeners();
            socket.destroy();
            resolve(ok);
        };
        socket.setTimeout(1000);
        socket.once("connect", () => done(true));
        socket.once("error", () => done(false));
        socket.once("timeout", () => done(false));
    });
}

async function waitForPostgres(host, targetPort, runtime) {
    const deadline = Date.now() + 30_000;
    const command = runtime ?? "pg_isready";
    const args = runtime
        ? ["exec", postgresContainerName, "pg_isready", "-h", "127.0.0.1", "-t", "1"]
        : ["-h", host, "-p", String(targetPort), "-t", "1"];
    while (Date.now() < deadline) {
        if (await canConnectTcp(host, targetPort)
            && spawnSync(command, args, { stdio: "ignore", timeout: 3000 }).status === 0) {
            return true;
        }
        await delay(1000);
    }
    return false;
}

function runContainerCommand(runtime, args, description) {
    const result = spawnSync(runtime, args, {
        cwd: repoRoot,
        encoding: "utf8",
        stdio: "inherit"
    });
    if (result.status !== 0) {
        throw new Error(`${description} failed with exit code ${result.status ?? "unknown"}`);
    }
}

export async function ensureLocalPostgres(databaseUrl, { skipVariable, verbose = false }) {
    if (!databaseUrl || process.env[skipVariable] === "1") {
        return;
    }

    let parsed;
    try {
        parsed = new URL(databaseUrl);
    } catch {
        if (verbose) {
            console.warn("Skipping local Postgres setup because DATABASE_URL is not a valid URL.");
        }
        return;
    }

    if (!parsed.protocol.startsWith("postgres") || !isLocalHost(parsed.hostname)) {
        return;
    }

    const dbHost = parsed.hostname === "[::1]" ? "::1" : parsed.hostname;
    const dbPort = Number(parsed.port || "5432");
    if (await canConnectTcp(dbHost, dbPort)) {
        if (commandSucceeds("pg_isready", ["--version"])) {
            if (!(await waitForPostgres(dbHost, dbPort))) {
                throw new Error("Local PostgreSQL is listening but did not become ready within 30s.");
            }
        } else if (verbose) {
            console.warn("pg_isready is unavailable. Only TCP connectivity was checked.");
        }
        if (verbose) {
            console.log(`Local Postgres is already listening on ${dbHost}:${dbPort}.`);
        }
        return;
    }

    const runtime = ["podman", "docker"].find((name) => commandSucceeds(name, ["--version"]));
    if (!runtime) {
        throw new Error(
            [
                `Local Postgres is not listening on ${dbHost}:${dbPort}.`,
                "Install Docker or Podman, or start Postgres manually.",
                `Set ${skipVariable}=1 to skip this check.`
            ].join(" ")
        );
    }

    const dbName = decodeURIComponent(parsed.pathname.replace(/^\//, "") || "antirot_backend");
    const dbUser = decodeURIComponent(parsed.username || "antirot_backend");
    const dbPassword = decodeURIComponent(parsed.password || "antirot_backend");

    if (commandSucceeds(runtime, ["inspect", postgresContainerName])) {
        const mapping = spawnSync(runtime, [
            "inspect", "--format", '{{json (index .HostConfig.PortBindings "5432/tcp")}}', postgresContainerName
        ], { encoding: "utf8", timeout: 3000 });
        if (mapping.status === 0) {
            const bindings = JSON.parse(mapping.stdout);
            if (Array.isArray(bindings) && !bindings.some((entry) => Number(entry.HostPort) === dbPort)) {
                throw new Error(`Existing ${postgresContainerName} does not publish PostgreSQL on port ${dbPort}.`);
            }
        }
        console.log(`Starting existing ${postgresContainerName} container with ${runtime}.`);
        runContainerCommand(runtime, ["start", postgresContainerName], "Postgres container start");
    } else {
        console.log(`Creating ${postgresContainerName} local Postgres container with ${runtime}.`);
        runContainerCommand(
            runtime,
            [
                "run",
                "-d",
                "--name",
                postgresContainerName,
                "-e",
                `POSTGRES_USER=${dbUser}`,
                "-e",
                `POSTGRES_PASSWORD=${dbPassword}`,
                "-e",
                `POSTGRES_DB=${dbName}`,
                "-p",
                `${dbHost === "::1" ? "[::1]" : "127.0.0.1"}:${dbPort}:5432`,
                "postgres:16-alpine"
            ],
            "Postgres container create"
        );
    }

    if (!(await waitForPostgres(dbHost, dbPort, runtime))) {
        throw new Error(`Postgres did not start listening on ${dbHost}:${dbPort} within 30s.`);
    }
    if (verbose) {
        console.log(`Local Postgres is ready on ${dbHost}:${dbPort}.`);
    }
}
