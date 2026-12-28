"use client";

import {
    ChevronRight,
    ClipboardList,
    Loader2,
    Mic,
    RefreshCw,
    Send,
    Square,
    Trash2,
    Volume2
} from "lucide-react";
import type { FormEvent } from "react";
import { useEffect, useMemo, useRef, useState } from "react";
import type { MicVAD } from "@ricky0123/vad-web";

const BACKEND_URL = process.env.NEXT_PUBLIC_ANTIROT_BACKEND_URL || "https://api.antirot.org";
const GOOGLE_WEB_CLIENT_ID = process.env.NEXT_PUBLIC_GOOGLE_WEB_CLIENT_ID || "";
const DEVICE_ID_STORAGE_KEY = "antirot:deviceId";
const DEVICE_TOKEN_STORAGE_KEY = "antirot:deviceToken";
const VAD_SAMPLE_RATE = 16000;
const VAD_MIN_UPLOAD_SECONDS = 10;
const VAD_PREFERRED_UPLOAD_SECONDS = 30;
const VAD_HARD_UPLOAD_SECONDS = 60;
const VAD_SETTLED_SILENCE_MS = 1500;
const REPORT_WINDOW_MS = 30 * 60 * 1000;
const ONBOARDING_NAME_STORAGE_KEY = "antirot:onboardingName";
const ONBOARDING_NAME_SENT_STORAGE_KEY = "antirot:onboardingNameSent";

type Role = "user" | "coach" | "system";
type Status = "idle" | "loading" | "ok" | "fail";
type RuntimeStateName = "onboarding" | "idle" | "working" | "break" | "sleeping" | "vacation" | "unknown";

type ChatMessage = {
    id: string;
    role: Role;
    text: string;
    at: Date | null;
    audioUrl?: string;
    audioSeconds?: number;
};

const initialMessages: ChatMessage[] = [
    {
        id: "welcome",
        role: "system",
        text: "Antirot Lab is ready. Start the backend, then use voice, chat, or direct state actions.",
        at: null
    }
];

type RuntimeState = {
    state: string;
    sourceTool: string | null;
    metadata: string;
};

type Snapshot = {
    runtimeState: RuntimeState | null;
    todayWorkLogKey?: string;
};

type PendingAlarm = {
    id: string;
    kind: string;
    seriesId?: string;
    severity: string;
    title?: string;
    message?: string;
    fire_at?: string;
    fireAt?: string;
};

type MemoryResponse = {
    content: string;
    updatedAt?: string;
};

type GoogleCredentialResponse = {
    credential?: string;
    select_by?: string;
};

type GoogleIdConfiguration = {
    client_id: string;
    callback: (response: GoogleCredentialResponse) => void;
    ux_mode?: "popup" | "redirect";
};

type GoogleButtonOptions = {
    theme?: "outline" | "filled_blue" | "filled_black";
    size?: "large" | "medium" | "small";
    type?: "standard" | "icon";
    shape?: "rectangular" | "pill" | "circle" | "square";
    text?: "signin_with" | "signup_with" | "continue_with" | "signin";
    width?: number;
};

declare global {
    interface Window {
        google?: {
            accounts: {
                id: {
                    initialize: (config: GoogleIdConfiguration) => void;
                    renderButton: (parent: HTMLElement, options: GoogleButtonOptions) => void;
                };
            };
        };
    }
}

type SessionAction = {
    label: string;
    message: string;
};

type GoogleAuthBackendResponse = {
    ok: boolean;
    deviceToken: string;
    deviceId: string;
    userId: string;
};

type SpeechChunkItem = {
    blob: Blob;
    reason: string;
    seconds: number;
    sequence: number;
};

type SpeechTranscriptResult = {
    text: string;
    seconds: number;
    reason: string;
    error?: string;
};

type ReportEvent = {
    id: string;
    at: string;
    kind: string;
    summary: string;
    detail?: string;
};

type CreateReportResponse = {
    ok: boolean;
    reportId: string;
    savedAt: string;
};

type ReportMemorySnapshot = {
    key: string;
    content: string;
    previous?: string;
    summary: string;
};

const memoryTabs = [
    { key: "tasks", label: "Tasks" },
    { key: "routine", label: "Routine" },
    { key: "sleep", label: "Sleep" },
    { key: "behavior", label: "Behavior" },
    { key: "durable", label: "Durable" },
    { key: "longterm", label: "Goals" },
    { key: "work", label: "Work Log" }
];

const sessionActions: Partial<Record<RuntimeStateName, SessionAction>> = {
    idle: {
        label: "Start Work",
        message: "I am ready to work. Start the task we just picked."
    },
    working: {
        label: "Done",
        message: "Done. I finished the current task. Ask me how much of it was actually productive before closing it."
    }
};

function timeLabel(date: Date | null) {
    return date?.toLocaleTimeString([], {
        hour: "2-digit",
        minute: "2-digit",
        second: "2-digit"
    }) ?? "ready";
}

class BackendError extends Error {
    constructor(readonly status: number, body: unknown) {
        super(`${status}: ${JSON.stringify(body).slice(0, 500)}`);
    }
}

function runtimeStateName(state?: string): RuntimeStateName {
    if (
        state === "onboarding" ||
        state === "idle" ||
        state === "working" ||
        state === "break" ||
        state === "sleeping" ||
        state === "vacation"
    ) {
        return state;
    }
    return "unknown";
}

function currentDeviceToken() {
    if (typeof window !== "undefined") {
        return window.localStorage.getItem(DEVICE_TOKEN_STORAGE_KEY) || "";
    }
    return "";
}

async function backendJson<T>(path: string, init: RequestInit = {}, authToken?: string): Promise<T> {
    const headers = new Headers(init.headers);
    const scopedToken = authToken === undefined ? currentDeviceToken() : authToken;
    if (scopedToken) {
        headers.set("Authorization", `Bearer ${scopedToken}`);
    }
    if (init.body && !(init.body instanceof FormData)) {
        headers.set("Content-Type", "application/json");
    }

    const response = await fetch(`${BACKEND_URL}${path}`, {
        ...init,
        headers
    });
    const text = await response.text();
    let body: unknown = {};
    try {
        body = text ? JSON.parse(text) : {};
    } catch {
        body = { raw: text };
    }
    if (!response.ok) {
        throw new BackendError(response.status, body);
    }
    return body as T;
}

function concatFloat32(chunks: Float32Array[]) {
    const length = chunks.reduce((total, chunk) => total + chunk.length, 0);
    const combined = new Float32Array(length);
    let offset = 0;
    for (const chunk of chunks) {
        combined.set(chunk, offset);
        offset += chunk.length;
    }
    return combined;
}

function loadCachedOnboardingName() {
    if (typeof window === "undefined") {
        return "";
    }
    return window.localStorage.getItem(ONBOARDING_NAME_STORAGE_KEY) ?? "";
}

function loadCachedNamePromptSent() {
    if (typeof window === "undefined") {
        return false;
    }
    return window.localStorage.getItem(ONBOARDING_NAME_SENT_STORAGE_KEY) === "true";
}

function normalizeForReport(value: unknown) {
    return JSON.stringify(value, null, 2);
}

function summarizeMemoryDiff(previous: string, next: string) {
    const previousLines = previous.split("\n");
    const nextLines = next.split("\n");
    const maxLines = Math.max(previousLines.length, nextLines.length);
    let changedLines = 0;
    for (let index = 0; index < maxLines; index += 1) {
        if ((previousLines[index] ?? "") !== (nextLines[index] ?? "")) {
            changedLines += 1;
        }
    }
    return `${changedLines} line(s) changed, ${previous.length} -> ${next.length} chars`;
}

function describeSnapshotChange(previous: Snapshot | null, next: Snapshot) {
    const changes: string[] = [];
    const previousState = previous?.runtimeState;
    const nextState = next.runtimeState;
    if (!previousState && nextState) {
        changes.push(`Runtime state observed: ${nextState.state} from ${nextState.sourceTool ?? "unknown"}`);
    } else if (previousState && !nextState) {
        changes.push(`Runtime state cleared from ${previousState.state}`);
    } else if (previousState && nextState) {
        if (previousState.state !== nextState.state) {
            changes.push(`Runtime state: ${previousState.state} -> ${nextState.state}`);
        }
        if (previousState.sourceTool !== nextState.sourceTool) {
            changes.push(`State source: ${previousState.sourceTool ?? "none"} -> ${nextState.sourceTool ?? "none"}`);
        }
        if (previousState.metadata !== nextState.metadata) {
            changes.push(`State metadata changed: ${previousState.metadata} -> ${nextState.metadata}`);
        }
    }

    return changes;
}

function reportWindowStartIso(now = new Date()) {
    return new Date(now.getTime() - REPORT_WINDOW_MS).toISOString();
}

function reportEventIsRedundant(event: ReportEvent) {
    return [
        "alarms.pending",
        "backend.health",
        "chat.coach",
        "chat.system",
        "chat.user",
        "chat.send",
        "diagnostics.prompt",
        "llm.reply",
        "memory.observed"
    ].includes(event.kind);
}

// ─── Main Component ───────────────────────────────────────────────

export default function AntirotLabPage() {
    const [connection, setConnection] = useState<Status>("idle");
    const [testMode, setTestMode] = useState<Status>("idle");
    const [busy, setBusy] = useState(false);
    const [recording, setRecording] = useState(false);
    const [autoSpeak, setAutoSpeak] = useState(true);
    const autoSpeakRef = useRef(autoSpeak);
    const [messages, setMessages] = useState<ChatMessage[]>(() => [...initialMessages]);
    const [draft, setDraft] = useState("");
    const [onboardingName, setOnboardingName] = useState("");
    const [namePromptSent, setNamePromptSent] = useState(false);
    const [snapshot, setSnapshot] = useState<Snapshot | null>(null);
    const [pendingAlarms, setPendingAlarms] = useState<PendingAlarm[]>([]);
    const [memoryKey, setMemoryKey] = useState("tasks");
    const [memoryContent, setMemoryContent] = useState("Memory will load after the backend connects.");
    const [speechStatus, setSpeechStatus] = useState("VAD speech chunks ready.");
    const [lastError, setLastError] = useState("");
    const [googleStatus, setGoogleStatus] = useState("Google web sign-in not loaded.");
    const [googleResult, setGoogleResult] = useState("Use this to compare browser Google login with the iOS app.");
    const [reportStatus, setReportStatus] = useState("Report captures the last 30 minutes.");
    const [isReporting, setIsReporting] = useState(false);
    const [browserReady, setBrowserReady] = useState(false);

    // Collapsible side panel sections
    const [openSections, setOpenSections] = useState<Record<string, boolean>>({
        controls: true,
        memory: true,
        alarms: false,
        diagnostics: false,
        google: false,
        report: false
    });

    const googleButtonRef = useRef<HTMLDivElement | null>(null);
    const chatLogRef = useRef<HTMLDivElement | null>(null);
    const vadRef = useRef<MicVAD | null>(null);
    const vadStreamRef = useRef<MediaStream | null>(null);
    const vadBufferRef = useRef<Float32Array[]>([]);
    const vadBufferSecondsRef = useRef(0);
    const vadFlushTimerRef = useRef<ReturnType<typeof setTimeout> | null>(null);
    const nextSpeechSequenceRef = useRef(0);
    const nextTranscriptSequenceRef = useRef(0);
    const pendingTranscriptResultsRef = useRef(new Map<number, SpeechTranscriptResult>());
    const speechInFlightRef = useRef(0);
    const conversationRef = useRef<AbortController | null>(null);
    const sessionRef = useRef<{ token: string; deviceId: string | null } | null>(null);
    const healthRequestRef = useRef<AbortController | null>(null);
    const snapshotRequestRef = useRef(0);
    const alarmRequestRef = useRef(0);
    const memoryRequestRef = useRef(0);
    const selectedMemoryRef = useRef("tasks");
    const audioUrlsRef = useRef(new Set<string>());
    const playbackRequestRef = useRef(0);
    const playingAudioRef = useRef<HTMLAudioElement | null>(null);
    const vadStartingRef = useRef(false);
    const vadStoppingRef = useRef(false);
    const vadHardStopRef = useRef<ReturnType<typeof setTimeout> | null>(null);
    const reportEventsRef = useRef<ReportEvent[]>([]);
    const memorySnapshotsRef = useRef(new Map<string, string>());
    const lastSnapshotRef = useRef<Snapshot | null>(null);

    const stateName = runtimeStateName(snapshot?.runtimeState?.state);
    const stateSource = snapshot?.runtimeState?.sourceTool ?? "none";
    const showNamePrompt = browserReady && testMode === "ok" && snapshot !== null
        && (!snapshot.runtimeState || stateName === "onboarding") && !namePromptSent;

    const sessionAction = sessionActions[stateName];
    const visiblePendingAlarms = useMemo(
        () => collapsePendingAlarmsToNextReminder(pendingAlarms),
        [pendingAlarms]
    );

    useEffect(() => {
        const checkSession = () => {
            if (sessionRef.current && !sessionMatches()) retireChangedSession();
        };
        window.addEventListener("storage", checkSession);
        void bootLab();
        return () => {
            window.removeEventListener("storage", checkSession);
            healthRequestRef.current?.abort();
            retireConversation();
        };
    }, []);

    useEffect(() => {
        setOnboardingName(loadCachedOnboardingName());
        setNamePromptSent(loadCachedNamePromptSent());
        setBrowserReady(true);
    }, []);

    useEffect(() => {
        if (!browserReady || !openSections.google) {
            return;
        }

        if (!GOOGLE_WEB_CLIENT_ID) {
            setGoogleStatus("Google web client ID missing.");
            setGoogleResult(
                "Create a Google OAuth client of type Web application, add http://localhost:3000 to Authorized JavaScript origins, then set GOOGLE_WEB_CLIENT_ID and NEXT_PUBLIC_GOOGLE_WEB_CLIENT_ID."
            );
            return;
        }

        function renderGoogleButton() {
            const container = googleButtonRef.current;
            if (!container || !window.google || container.hasChildNodes()) {
                return;
            }

            window.google.accounts.id.initialize({
                client_id: GOOGLE_WEB_CLIENT_ID,
                callback: (response) => void handleGoogleCredential(response),
                ux_mode: "popup"
            });
            window.google.accounts.id.renderButton(container, {
                theme: "filled_black",
                size: "large",
                type: "standard",
                shape: "pill",
                text: "signin_with",
                width: 260
            });
            setGoogleStatus((current) => current === "Google web sign-in not loaded." || current === "Google script failed to load." ? "Google button ready." : current);
        }

        if (window.google) {
            renderGoogleButton();
            return;
        }

        const existingScript = document.querySelector<HTMLScriptElement>("script[data-antirot-google-signin]");
        if (existingScript) {
            existingScript.addEventListener("load", renderGoogleButton, { once: true });
            return () => existingScript.removeEventListener("load", renderGoogleButton);
        }

        const script = document.createElement("script");
        script.src = "https://accounts.google.com/gsi/client";
        script.async = true;
        script.defer = true;
        script.dataset.antirotGoogleSignin = "true";
        script.addEventListener("load", renderGoogleButton, { once: true });
        script.addEventListener("error", () => {
            script.remove();
            setGoogleStatus("Google script failed to load.");
            setGoogleResult("The browser could not load https://accounts.google.com/gsi/client.");
        }, { once: true });
        document.head.appendChild(script);

        return () => script.removeEventListener("load", renderGoogleButton);
    }, [browserReady, openSections.google]);

    useEffect(() => {
        const chatLog = chatLogRef.current;
        if (!chatLog) {
            return;
        }
        chatLog.scrollTop = chatLog.scrollHeight;
    }, [messages]);

    // ─── Toggle section ───────────────────────────────────────────

    function toggleSection(key: string) {
        setOpenSections((current) => ({ ...current, [key]: !current[key] }));
    }

    function sectionHeader(key: string, title: string) {
        return (
            <div className="panel-section-header">
                <h3>
                    <button type="button" aria-expanded={openSections[key]} onClick={() => toggleSection(key)}
                        style={{ display: "flex", alignItems: "center", justifyContent: "space-between", width: "100%",
                            background: "transparent", border: 0, font: "inherit", letterSpacing: "inherit",
                            textTransform: "inherit", color: "inherit", cursor: "pointer" }}>
                        {title}
                        <ChevronRight size={12} className={`toggle-icon${openSections[key] ? " open" : ""}`} />
                    </button>
                </h3>
            </div>
        );
    }

    // ─── Backend logic (unchanged) ────────────────────────────────

    async function handleGoogleCredential(response: GoogleCredentialResponse) {
        const credential = response.credential?.trim();
        if (!credential) {
            setGoogleStatus("Google returned no credential.");
            setGoogleResult(JSON.stringify(response, null, 2));
            recordEvent("auth.google.empty", "Google returned no credential.", normalizeForReport(response));
            return;
        }

        setGoogleStatus("Google token received. Posting to Antirot backend...");
        setGoogleResult(`Credential JWT received (${credential.length} chars).`);
        recordEvent("auth.google.token", `Google credential received (${credential.length} chars).`);

        const signal = conversationSignal();
        try {
            const result = await backendJson<GoogleAuthBackendResponse>(
                "/v1/auth/google",
                {
                    method: "POST",
                    signal,
                    body: JSON.stringify({
                        idToken: credential,
                        deviceId: `frontend-google-${crypto.randomUUID()}`,
                        platform: "web",
                        appVersion: "frontend-lab",
                        notificationCapability: "browser_test",
                        usageCapability: "none"
                    })
                },
                ""
            );
            if (signal.aborted) return;
            if (!sessionMatches()) {
                retireChangedSession();
                return;
            }
            if (!result?.ok || ![result.deviceId, result.deviceToken, result.userId].every(value => typeof value === "string" && value.trim())) {
                throw new Error("Invalid sign-in response.");
            }
            const previousId = window.localStorage.getItem(DEVICE_ID_STORAGE_KEY);
            window.localStorage.setItem(DEVICE_ID_STORAGE_KEY, result.deviceId);
            try {
                window.localStorage.setItem(DEVICE_TOKEN_STORAGE_KEY, result.deviceToken);
            } catch (error) {
                if (previousId === null) window.localStorage.removeItem(DEVICE_ID_STORAGE_KEY);
                else window.localStorage.setItem(DEVICE_ID_STORAGE_KEY, previousId);
                throw error;
            }
            window.localStorage.removeItem(ONBOARDING_NAME_STORAGE_KEY);
            window.localStorage.removeItem(ONBOARDING_NAME_SENT_STORAGE_KEY);
            clearConversation();
            setMessages([...initialMessages]);
            setMemoryContent("Loading memory…");
            setLastError("");
            setTestMode("ok");
            setGoogleStatus("Backend Google login succeeded.");
            setGoogleResult(`Signed in as ${result.userId}.`);
            recordEvent("auth.google.success", "Backend Google login succeeded.");
            await refreshAll();
        } catch (error) {
            if (signal.aborted) return;
            const message = error instanceof Error ? error.message : String(error);
            setGoogleStatus("Backend Google login failed.");
            setGoogleResult(message);
            recordEvent("auth.google.fail", `Backend Google login failed: ${message}`);
        }
    }

    function recordEvent(kind: string, summary: string, detail?: string) {
        const now = new Date();
        const cutoff = now.getTime() - REPORT_WINDOW_MS;
        const nextEvent: ReportEvent = {
            id: `${now.getTime()}-${Math.random().toString(16).slice(2)}`,
            at: now.toISOString(),
            kind,
            summary,
            ...(detail ? { detail } : {})
        };
        reportEventsRef.current = [
            ...reportEventsRef.current.filter((event) => new Date(event.at).getTime() >= cutoff),
            nextEvent
        ];
    }

    function recordFallback(scope: string, error: unknown, impact: string) {
        const reason = error instanceof Error ? error.message : String(error);
        const message = `🔴 FALLBACK: ${scope} - Reason: ${reason} - Impact: ${impact}`;
        setLastError(message);
        recordEvent("fallback", message);
    }

    function trackSnapshotChange(source: string, next: Snapshot) {
        const changes = describeSnapshotChange(lastSnapshotRef.current, next);
        if (changes.length > 0) {
            recordEvent("state.snapshot", `${source}: ${changes.length} state change(s)`, changes.join("\n\n"));
        }
        lastSnapshotRef.current = next;
    }

    function trackMemoryObservation(key: string, content: string, source: string) {
        const previous = memorySnapshotsRef.current.get(key);
        if (previous !== undefined && previous !== content) {
            recordEvent(
                "memory.changed",
                `${source}: ${key}.md changed (${summarizeMemoryDiff(previous, content)})`,
                [`Before:\n${previous}`, `After:\n${content}`].join("\n\n---\n\n")
            );
        }
        memorySnapshotsRef.current.set(key, content);
    }

    function pushMessage(role: Role, text: string, extras: Partial<Pick<ChatMessage, "audioUrl" | "audioSeconds">> = {}) {
        recordEvent(
            `chat.${role}`,
            `${role === "coach" ? "Antirot" : role} message${extras.audioSeconds ? ` (${extras.audioSeconds.toFixed(1)}s audio)` : ""}`,
            text
        );
        setMessages((current) => [
            ...current,
            {
                id: `${Date.now()}-${Math.random().toString(16).slice(2)}`,
                role,
                text,
                at: new Date(),
                ...extras
            }
        ]);
    }


    function conversationSignal() {
        if (!conversationRef.current || conversationRef.current.signal.aborted) {
            conversationRef.current = new AbortController();
            sessionRef.current = {
                token: currentDeviceToken(),
                deviceId: window.localStorage.getItem(DEVICE_ID_STORAGE_KEY)
            };
        }
        return conversationRef.current.signal;
    }

    function sessionMatches() {
        return sessionRef.current?.token === currentDeviceToken()
            && sessionRef.current.deviceId === window.localStorage.getItem(DEVICE_ID_STORAGE_KEY);
    }

    function retireChangedSession() {
        clearConversation();
        setTestMode("idle");
        setMessages([...initialMessages]);
        setMemoryContent("Session changed. Reload to load account memory.");
        setGoogleStatus("Browser session changed.");
        setGoogleResult("Reload to use the current browser session.");
    }

    function retireConversation() {
        sessionRef.current = null;
        conversationRef.current?.abort();
        vadStreamRef.current?.getTracks().forEach((track) => track.stop());
        vadStreamRef.current = null;
        void cleanupVad().catch((error: unknown) => {
            console.error("Antirot microphone cleanup failed.", error);
        });
        playingAudioRef.current?.pause();
        playingAudioRef.current = null;
        for (const url of audioUrlsRef.current) URL.revokeObjectURL(url);
        audioUrlsRef.current.clear();
    }

    function clearConversation(keepOnboarding = false) {
        retireConversation();
        vadStartingRef.current = false;
        vadStoppingRef.current = false;
        vadBufferRef.current = [];
        vadBufferSecondsRef.current = 0;
        pendingTranscriptResultsRef.current.clear();
        nextTranscriptSequenceRef.current = nextSpeechSequenceRef.current;
        speechInFlightRef.current = 0;
        reportEventsRef.current = [];
        memorySnapshotsRef.current.clear();
        lastSnapshotRef.current = null;
        setSnapshot(null);
        setPendingAlarms([]);
        setBusy(false);
        setRecording(false);
        setDraft("");
        setLastError("");
        if (!keepOnboarding) {
            setOnboardingName("");
            setNamePromptSent(false);
        }
        setSpeechStatus("VAD speech chunks ready.");
        setIsReporting(false);
        setReportStatus("Report captures the last 30 minutes.");
    }

    async function labJson<T>(path: string, init: RequestInit, signal: AbortSignal): Promise<T> {
        try {
            signal.throwIfAborted();
            const session = sessionRef.current;
            if (!session || !sessionMatches()) {
                retireChangedSession();
                throw new Error("Browser session changed.");
            }
            const result = await backendJson<T>(path, { ...init, signal }, session.token);
            if (!signal.aborted && !sessionMatches()) {
                retireChangedSession();
                throw new Error("Browser session changed.");
            }
            return result;
        } catch (error) {
            if (!signal.aborted && error instanceof BackendError && error.status === 401) {
                if (!sessionMatches()) {
                    retireChangedSession();
                    throw error;
                }
                window.localStorage.removeItem(ONBOARDING_NAME_STORAGE_KEY);
                window.localStorage.removeItem(ONBOARDING_NAME_SENT_STORAGE_KEY);
                window.localStorage.removeItem(DEVICE_ID_STORAGE_KEY);
                window.localStorage.removeItem(DEVICE_TOKEN_STORAGE_KEY);
                clearConversation();
                setTestMode("idle");
                setMessages([...initialMessages]);
                setMemoryContent("Sign in to load account memory.");
                setGoogleStatus("Backend session expired.");
                setGoogleResult("Sign in with Google to continue.");
                setLastError("Your session expired. Sign in again to continue.");
            }
            throw error;
        }
    }

    async function resetBrowserConversation() {
        if (sessionRef.current && !sessionMatches()) {
            retireChangedSession();
            return;
        }
        clearConversation(true);
        recordEvent("button.resetConversation", "Reset browser conversation pressed.");
        setMemoryContent("Local conversation reset. Server memory was preserved.");
        setMessages([...initialMessages, {
            id: `reset-${Date.now()}`,
            role: "system",
            text: "Browser conversation reset. Canonical backend memory was not modified.",
            at: new Date()
        }]);
        if (currentDeviceToken()) await refreshAll();
        else setTestMode("idle");
    }

    function handleError(error: unknown, fallback: string) {
        const message = error instanceof Error ? error.message : fallback;
        setLastError(message);
        recordEvent("error", `${fallback}: ${message}`);
        pushMessage("system", `${fallback}: ${message}`);
    }

    async function bootLab() {
        healthRequestRef.current?.abort();
        const request = new AbortController();
        healthRequestRef.current = request;
        const { signal } = request;
        const session = conversationSignal();
        recordEvent("button.resetLab", "Reset lab / boot flow started.");
        setConnection("loading");
        setLastError("");
        try {
            await backendJson<{ ok: boolean }>("/v1/health", { method: "GET", signal }, "");
            if (signal.aborted) return;
            setConnection("ok");
            recordEvent("backend.health", `Backend health online at ${BACKEND_URL}.`);
        } catch (error) {
            if (signal.aborted) return;
            setConnection("fail");
            handleError(error, "Backend health check failed");
            return;
        }

        if (session.aborted) return;
        if (!currentDeviceToken()) {
            setTestMode("idle");
            return;
        }
        await refreshAll();
    }

    async function refreshAll() {
        const signal = conversationSignal();
        if (!currentDeviceToken()) return;
        loadDiagnostics();
        await Promise.allSettled([
            loadSnapshot(signal).then((fresh) => {
                if (!signal.aborted && fresh !== undefined) return loadMemory(selectedMemoryRef.current, signal, fresh);
            }),
            loadPendingAlarms(signal)
        ]);
    }

    async function loadSnapshot(signal: AbortSignal) {
        const request = ++snapshotRequestRef.current;
        try {
            const next = await labJson<Snapshot>("/v1/state", {}, signal);
            if (signal.aborted || request !== snapshotRequestRef.current) return;
            if (!next || (next.runtimeState !== null && typeof next.runtimeState?.state !== "string") ||
                (next.runtimeState?.sourceTool != null && typeof next.runtimeState.sourceTool !== "string") ||
                (next.todayWorkLogKey != null && typeof next.todayWorkLogKey !== "string")) {
                throw new Error("Invalid account state response.");
            }
            setSnapshot(next);
            setTestMode("ok");
            trackSnapshotChange("state refresh", next);
            return true;
        } catch (error) {
            if (signal.aborted || request !== snapshotRequestRef.current) return;
            recordFallback("runtime snapshot refresh failed", error, "the last known state remains visible");
            return false;
        }
    }

    async function loadPendingAlarms(signal: AbortSignal) {
        const request = ++alarmRequestRef.current;
        try {
            const deviceId = window.localStorage.getItem(DEVICE_ID_STORAGE_KEY);
            if (!deviceId) return;
            const alarms = await labJson<PendingAlarm[]>(
                `/v1/alarms/pending?deviceId=${encodeURIComponent(deviceId)}&preview=true&limit=200`, {}, signal
            );
            if (!Array.isArray(alarms) || !alarms.every(alarm =>
                typeof alarm?.id === "string" && typeof alarm.kind === "string" &&
                typeof alarm.severity === "string" && (alarm.title == null || typeof alarm.title === "string")
            )) throw new Error("Invalid pending alarm response.");
            if (!signal.aborted && request === alarmRequestRef.current) setPendingAlarms(alarms);
        } catch (error) {
            if (signal.aborted || request !== alarmRequestRef.current) return;
            recordFallback("pending alarm refresh failed", error, "the last known alarms remain visible");
        }
    }

    function memoryTargetKey(key: string) {
        return key === "work" ? lastSnapshotRef.current?.todayWorkLogKey : key;
    }

    function selectMemory(key: string) {
        if (key !== selectedMemoryRef.current) setMemoryContent("Loading memory…");
        selectedMemoryRef.current = key;
        setMemoryKey(key);
        void loadMemory(key, conversationSignal());
    }

    async function loadMemory(key: string, signal: AbortSignal, freshState?: boolean) {
        const request = ++memoryRequestRef.current;
        if (key === "work" && freshState === undefined) freshState = !!(await loadSnapshot(signal));
        if (signal.aborted || request !== memoryRequestRef.current || key !== selectedMemoryRef.current) return;
        const targetKey = key === "work" && !freshState ? undefined : memoryTargetKey(key);
        if (!targetKey) {
            setMemoryContent("Refresh the account state to load today’s work log.");
            return;
        }
        const isCurrent = () => !signal.aborted && request === memoryRequestRef.current
            && key === selectedMemoryRef.current;
        try {
            const memory = await labJson<MemoryResponse>(`/v1/memory/${encodeURIComponent(targetKey)}`, {}, signal);
            if (!isCurrent()) return;
            if (typeof memory?.content !== "string") throw new Error("Invalid memory response.");
            setMemoryContent(memory.content || "# Empty\n");
            trackMemoryObservation(targetKey, memory.content || "# Empty\n", "memory tab load");
        } catch (error) {
            if (!isCurrent()) return;
            setMemoryContent(error instanceof Error ? `Could not load ${targetKey}: ${error.message}` : `Could not load ${targetKey}.`);
        }
    }

    function loadDiagnostics() {
        recordEvent("diagnostics.disabled", "Admin prompt diagnostics are intentionally unavailable in browser code.");
    }

    async function sendChat(text: string, actionLabel?: string) {
        const trimmed = text.trim();
        if (!trimmed || busy || !currentDeviceToken()) {
            return;
        }
        const signal = conversationSignal();
        if (Array.from(trimmed).length > 12_000) {
            handleError(new Error("Messages can contain at most 12,000 characters."), "Coach chat failed");
            return;
        }
        const requestId = crypto.randomUUID();
        const visible = actionLabel ?? trimmed;
        setBusy(true);
        if (!actionLabel) setDraft("");
        recordEvent("chat.send", "User sent chat to coach.", visible);
        pushMessage("user", visible);
        try {
            const reply = await labJson<{ ok: boolean; reply: string }>("/v1/chat", {
                method: "POST",
                body: JSON.stringify({ message: trimmed, requestId })
            }, signal);
            if (signal.aborted) return;
            if (typeof reply?.reply !== "string" || !reply.ok) throw new Error("Invalid chat response.");
            recordEvent("llm.reply", "Coach LLM reply received.", reply.reply);
            pushMessage("coach", reply.reply);
            if (autoSpeakRef.current) {
                void speakText(reply.reply, true);
            }
            await refreshAll();
        } catch (error) {
            if (signal.aborted) return;
            if (!actionLabel) setDraft(current => current || text);
            handleError(error, "Coach chat failed");
        } finally {
            if (!signal.aborted) setBusy(false);
        }
    }

    async function handleSubmit(event: FormEvent<HTMLFormElement>) {
        event.preventDefault();
        await sendChat(draft);
    }

    async function submitOnboarding(event: FormEvent<HTMLFormElement>) {
        event.preventDefault();
        const signal = conversationSignal();
        if (!sessionMatches()) {
            retireChangedSession();
            return;
        }
        const name = onboardingName.trim();
        if (!name) {
            return;
        }
        if (Array.from(name).length > 120) {
            setLastError("Name must be at most 120 characters.");
            return;
        }
        setLastError("");
        recordEvent("onboarding.name", `Onboarding name submitted: ${name}`);
        setBusy(true);
        try {
            window.localStorage.setItem(ONBOARDING_NAME_STORAGE_KEY, name);
            const timezone = Intl.DateTimeFormat().resolvedOptions().timeZone || "UTC";
            const response = await labJson<{ ok: boolean; name: string; timezone: string; reply: string }>("/v1/profile/onboarding", {
                method: "POST",
                body: JSON.stringify({ name, timezone })
            }, signal);
            if (signal.aborted) return;
            if (!response?.ok || typeof response.reply !== "string") throw new Error("Invalid onboarding response.");
            window.localStorage.setItem(ONBOARDING_NAME_SENT_STORAGE_KEY, "true");
            setNamePromptSent(true);
            pushMessage("coach", response.reply);
            await refreshAll();
        } catch (error) {
            if (signal.aborted) return;
            if (sessionMatches()) window.localStorage.removeItem(ONBOARDING_NAME_SENT_STORAGE_KEY);
            setNamePromptSent(false);
            handleError(error, "Onboarding profile failed");
        } finally {
            if (!signal.aborted) setBusy(false);
        }
    }

    async function sendStateAction(action: SessionAction) {
        recordEvent("button.stateAction", `${action.label} pressed.`);
        await sendChat(action.message, action.label);
    }

    async function acknowledgeAlarm(alarmId: string, action: "ack" | "dismiss" | "snooze" | "clear") {
        const signal = conversationSignal();
        recordEvent("button.alarmAction", `Alarm ${action} pressed for ${alarmId}.`);
        try {
            const deviceId = window.localStorage.getItem(DEVICE_ID_STORAGE_KEY);
            if (!deviceId) {
                throw new Error("Sign in with Google to load the browser's alarm device ID.");
            }
            await labJson(`/v1/alarms/${encodeURIComponent(alarmId)}/${action}`, {
                method: "POST",
                body: JSON.stringify({
                    deviceId,
                    action,
                    at: new Date().toISOString()
                })
            }, signal);
            if (!signal.aborted) await refreshAll();
        } catch (error) {
            if (!signal.aborted) handleError(error, "Alarm action failed");
        }
    }

    async function startRecording() {
        if (!currentDeviceToken() || vadStartingRef.current || vadRef.current) return;
        const signal = conversationSignal();
        recordEvent("button.voiceStart", "Voice capture start pressed.");
        if (!navigator.mediaDevices?.getUserMedia) {
            handleError(new Error("Microphone capture is unavailable in this browser."), "Voice capture failed");
            return;
        }
        vadStartingRef.current = true;
        try {
            clearVadFlushTimer();
            vadBufferRef.current = [];
            vadBufferSecondsRef.current = 0;
            const { MicVAD: BrowserMicVAD, utils } = await import("@ricky0123/vad-web");
            if (signal.aborted) return;
            const vad = await BrowserMicVAD.new({
                model: "v5",
                baseAssetPath: "/vad/",
                onnxWASMBasePath: "/vad/",
                positiveSpeechThreshold: 0.48,
                negativeSpeechThreshold: 0.32,
                preSpeechPadMs: 500,
                redemptionMs: 1800,
                minSpeechMs: 1000,
                submitUserSpeechOnPause: true,
                getStream: async () => {
                    const stream = await navigator.mediaDevices.getUserMedia({
                        audio: { channelCount: 1, echoCancellation: true, autoGainControl: true, noiseSuppression: true }
                    });
                    if (signal.aborted) {
                        stream.getTracks().forEach((track) => track.stop());
                        throw new DOMException("Recording reset", "AbortError");
                    }
                    vadStreamRef.current = stream;
                    return stream;
                },
                onSpeechStart: () => {
                    if (signal.aborted) return;
                    clearVadFlushTimer();
                    clearVadHardStop();
                    const remainingSeconds = VAD_HARD_UPLOAD_SECONDS - vadBufferSecondsRef.current;
                    vadHardStopRef.current = setTimeout(() => {
                        if (!signal.aborted) void stopRecording("hard-limit");
                    }, remainingSeconds * 1000);
                    setSpeechStatus("Listening: speech detected...");
                    recordEvent("voice.speechStart", "VAD detected speech.");
                },
                onSpeechRealStart: () => {
                    if (signal.aborted) return;
                    setSpeechStatus("Capturing utterance...");
                    recordEvent("voice.realStart", "VAD confirmed real speech.");
                },
                onVADMisfire: () => {
                    if (signal.aborted) return;
                    clearVadHardStop();
                    if (vadBufferSecondsRef.current >= VAD_MIN_UPLOAD_SECONDS) scheduleVadFlush(utils.encodeWAV);
                    setSpeechStatus("Ignored a very short voice blip.");
                    recordEvent("voice.misfire", "Ignored a very short voice blip.");
                },
                onSpeechEnd: (audio) => {
                    if (signal.aborted) return;
                    clearVadHardStop();
                    vadBufferRef.current.push(audio);
                    vadBufferSecondsRef.current += audio.length / VAD_SAMPLE_RATE;
                    const bufferedSeconds = vadBufferSecondsRef.current;
                    if (bufferedSeconds >= VAD_PREFERRED_UPLOAD_SECONDS) {
                        recordEvent("voice.bufferFlush", `Flushing ${bufferedSeconds.toFixed(1)}s voice buffer by threshold.`);
                        void flushVadBuffer(utils.encodeWAV, "vad-threshold");
                    } else if (bufferedSeconds >= VAD_MIN_UPLOAD_SECONDS) {
                        setSpeechStatus(`Buffered ${bufferedSeconds.toFixed(1)}s. Waiting for settled silence...`);
                        scheduleVadFlush(utils.encodeWAV);
                    } else {
                        setSpeechStatus(`Buffered ${bufferedSeconds.toFixed(1)}s. Minimum chunk is ${VAD_MIN_UPLOAD_SECONDS}s.`);
                    }
                }
            });
            if (signal.aborted) {
                await vad.destroy();
                return;
            }
            vadRef.current = vad;
            setRecording(true);
            setSpeechStatus("VAD listening. Speak naturally.");
            recordEvent("voice.started", "VAD voice capture started.");
        } catch (error) {
            if (signal.aborted) return;
            await cleanupVad();
            if (!signal.aborted) handleError(error, "Voice capture failed");
        } finally {
            if (!signal.aborted) vadStartingRef.current = false;
        }
    }

    async function stopRecording(reason = "manual-stop") {
        if (vadStoppingRef.current) return;
        const signal = conversationSignal();
        vadStoppingRef.current = true;
        recordEvent("button.voiceStop", `Voice capture stopped (${reason}).`);
        try {
            await cleanupVad();
            if (signal.aborted) return;
            await flushVadBufferFromPackage(reason, signal);
            if (signal.aborted) return;
            if (speechInFlightRef.current === 0) setSpeechStatus("VAD stopped.");
            else updateSpeechStatus();
        } catch (error) {
            if (!signal.aborted) handleError(error, "Voice capture failed");
        } finally {
            if (!signal.aborted) {
                vadStoppingRef.current = false;
                setRecording(false);
            }
        }
    }

    async function cleanupVad() {
        clearVadHardStop();
        clearVadFlushTimer();
        const vad = vadRef.current;
        const stream = vadStreamRef.current;
        vadRef.current = null;
        vadStreamRef.current = null;
        try {
            if (vad) await vad.destroy();
        } finally {
            stream?.getTracks().forEach((track) => track.stop());
        }
    }

    function clearVadHardStop() {
        if (vadHardStopRef.current !== null) {
            clearTimeout(vadHardStopRef.current);
            vadHardStopRef.current = null;
        }
    }

    function clearVadFlushTimer() {
        if (vadFlushTimerRef.current) {
            clearTimeout(vadFlushTimerRef.current);
            vadFlushTimerRef.current = null;
        }
    }

    function scheduleVadFlush(encodeWAV: (samples: Float32Array, format?: number, sampleRate?: number, numChannels?: number, bitDepth?: number) => ArrayBuffer) {
        clearVadFlushTimer();
        vadFlushTimerRef.current = setTimeout(() => {
            void flushVadBuffer(encodeWAV, "settled-silence");
        }, VAD_SETTLED_SILENCE_MS);
    }

    async function flushVadBufferFromPackage(reason: string, signal: AbortSignal) {
        if (!vadBufferRef.current.length) return;
        const { utils } = await import("@ricky0123/vad-web");
        if (!signal.aborted) await flushVadBuffer(utils.encodeWAV, reason);
    }

    async function flushVadBuffer(
        encodeWAV: (samples: Float32Array, format?: number, sampleRate?: number, numChannels?: number, bitDepth?: number) => ArrayBuffer,
        reason: string
    ) {
        clearVadFlushTimer();
        const chunks = vadBufferRef.current;
        const seconds = vadBufferSecondsRef.current;
        if (!chunks.length) {
            return;
        }
        vadBufferRef.current = [];
        vadBufferSecondsRef.current = 0;
        if (seconds < VAD_MIN_UPLOAD_SECONDS) {
            pushMessage("system", `Voice clip was too short. Record at least ${VAD_MIN_UPLOAD_SECONDS}s before sending.`);
            return;
        }
        const audio = concatFloat32(chunks);
        const maxSamples = VAD_HARD_UPLOAD_SECONDS * VAD_SAMPLE_RATE;
        const segments = Math.ceil(audio.length / maxSamples);
        const samplesPerSegment = Math.ceil(audio.length / segments);
        for (let offset = 0; offset < audio.length; offset += samplesPerSegment) {
            const segment = audio.subarray(offset, offset + samplesPerSegment);
            const duration = segment.length / VAD_SAMPLE_RATE;
            const wav = encodeWAV(segment, 1, VAD_SAMPLE_RATE, 1, 16);
            const blob = new Blob([wav], { type: "audio/wav" });
            const audioUrl = URL.createObjectURL(blob);
            audioUrlsRef.current.add(audioUrl);
            recordEvent("voice.chunk", `Captured ${duration.toFixed(1)}s voice chunk.`, `reason=${reason}, samples=${segment.length}`);
            pushMessage("user", "Voice message", { audioUrl, audioSeconds: duration });
            startSpeechTranscription({ blob, seconds: duration, reason, sequence: nextSpeechSequenceRef.current });
            nextSpeechSequenceRef.current += 1;
        }
    }

    function startSpeechTranscription(item: SpeechChunkItem) {
        speechInFlightRef.current += 1;
        setSpeechStatus(`Transcribing ${speechInFlightRef.current} speech chunk(s)...`);
        void transcribeVadBlob(item);
    }

    function updateSpeechStatus() {
        const inFlight = speechInFlightRef.current;
        const waiting = pendingTranscriptResultsRef.current.size;
        if (inFlight > 0 && waiting > 0) {
            setSpeechStatus(`Transcribing ${inFlight} chunk(s). ${waiting} result(s) waiting for earlier audio.`);
        } else if (inFlight > 0) {
            setSpeechStatus(`Transcribing ${inFlight} speech chunk(s)...`);
        } else if (waiting > 0) {
            setSpeechStatus(`${waiting} speech result(s) waiting for earlier audio.`);
        } else {
            setSpeechStatus("Speech chunks transcribed.");
        }
    }

    function flushOrderedSpeechResults() {
        while (pendingTranscriptResultsRef.current.has(nextTranscriptSequenceRef.current)) {
            const result = pendingTranscriptResultsRef.current.get(nextTranscriptSequenceRef.current);
            pendingTranscriptResultsRef.current.delete(nextTranscriptSequenceRef.current);
            nextTranscriptSequenceRef.current += 1;
            if (!result) {
                continue;
            }
            if (result.error) {
                recordEvent("speech.transcribe.fail", `Speech transcription failed for ${result.seconds.toFixed(1)}s chunk.`, result.error);
                pushMessage("system", `Speech-to-text failed: ${result.error}`);
                continue;
            }
            if (!result.text) {
                recordEvent("speech.transcribe.empty", `No transcript returned for ${result.seconds.toFixed(1)}s voice chunk.`);
                pushMessage("system", `No transcript returned for ${result.seconds.toFixed(1)}s voice chunk.`);
                continue;
            }
            recordEvent("speech.transcribe.success", `Transcript returned for ${result.seconds.toFixed(1)}s voice chunk.`, result.text);
            setDraft((current) => (current.trim() ? `${current.trim()} ${result.text}` : result.text));
        }
        updateSpeechStatus();
    }

    async function transcribeVadBlob({ blob, seconds, reason, sequence }: SpeechChunkItem) {
        const signal = conversationSignal();
        try {
            const form = new FormData();
            form.append("file", blob, "voice-segment.wav");
            const response = await labJson<{ ok: boolean; text: string }>("/v1/speech/transcribe", {
                method: "POST",
                body: form
            }, signal);
            if (signal.aborted) return;
            pendingTranscriptResultsRef.current.set(sequence, {
                text: response.text.trim(),
                seconds,
                reason
            });
        } catch (error) {
            if (signal.aborted) return;
            const message = error instanceof Error ? error.message : "Speech-to-text failed";
            setLastError(message);
            pendingTranscriptResultsRef.current.set(sequence, {
                text: "",
                seconds,
                reason,
                error: message
            });
        } finally {
            if (!signal.aborted) {
                speechInFlightRef.current = Math.max(0, speechInFlightRef.current - 1);
                flushOrderedSpeechResults();
            }
        }
    }

    async function speakText(text: string, automatic = false) {
        const clean = text.trim();
        if (!clean) {
            return;
        }
        const signal = conversationSignal();
        const request = ++playbackRequestRef.current;
        const isCurrent = () => !signal.aborted && request === playbackRequestRef.current;
        try {
            const response = await labJson<{ ok: boolean; audioBase64: string; contentType?: string }>("/v1/speech/synthesize", {
                method: "POST",
                body: JSON.stringify({ text: Array.from(clean).slice(0, 1200).join("") })
            }, signal);
            if (!isCurrent() || (automatic && !autoSpeakRef.current)) return;
            await playAudio(`data:${response.contentType ?? "audio/mpeg"};base64,${response.audioBase64}`);
            if (isCurrent()) recordEvent("speech.synthesize.success", `TTS playback started (${response.contentType ?? "audio/mpeg"}).`);
        } catch (error) {
            if (isCurrent()) handleError(error, "Text-to-speech failed");
        }
    }

    function playAudio(url: string) {
        playingAudioRef.current?.pause();
        const audio = new Audio(url);
        playingAudioRef.current = audio;
        return audio.play();
    }

    async function playVoiceMessage(url: string) {
        const signal = conversationSignal();
        const request = ++playbackRequestRef.current;
        try {
            await playAudio(url);
        } catch (error) {
            if (!signal.aborted && request === playbackRequestRef.current) {
                handleError(error, "Voice message playback failed");
            }
        }
    }

    async function loadReportMemorySnapshots(signal: AbortSignal) {
        const rows: ReportMemorySnapshot[] = [];
        for (const tab of memoryTabs) {
            const key = memoryTargetKey(tab.key);
            if (!key) continue;
            try {
                const memory = await labJson<MemoryResponse>(`/v1/memory/${encodeURIComponent(key)}`, {}, signal);
                if (signal.aborted) break;
                if (typeof memory?.content !== "string") throw new Error("Invalid memory response.");
                const content = memory.content || "# Empty\n";
                const previous = memorySnapshotsRef.current.get(key);
                const summary = previous === undefined
                    ? "No earlier browser-session baseline was observed; current content included."
                    : previous === content
                        ? "No change since the frontend last observed this file."
                        : summarizeMemoryDiff(previous, content);
                rows.push({
                    key,
                    content,
                    ...(previous !== undefined ? { previous } : {}),
                    summary
                });

            } catch (error) {
                if (signal.aborted) break;
                rows.push({
                    key,
                    content: error instanceof Error ? `Could not load ${key}: ${error.message}` : `Could not load ${key}.`,
                    summary: "Load failed during report capture."
                });
            }
        }
        return rows;
    }

    function buildReportMarkdown(events: ReportEvent[], memoryRows: ReportMemorySnapshot[], now = new Date()) {
        const windowStart = reportWindowStartIso(now);
        const reportCreated = now.toISOString();
        const timelineEvents = events.filter((event) => !reportEventIsRedundant(event));
        const eventLines = timelineEvents.length
            ? timelineEvents.map((event, index) => [
                `### ${index + 1}. ${event.kind} @ ${event.at}`,
                event.summary,
                event.detail ? `\n\`\`\`text\n${event.detail}\n\`\`\`` : ""
            ].filter(Boolean).join("\n")).join("\n\n")
            : "No non-chat state/action/error events were recorded in this 30-minute window.";

        const recentMessages = messages.filter(({ at }) =>
            at && at.getTime() >= now.getTime() - REPORT_WINDOW_MS && at <= now
        );
        const chatLines = recentMessages.length
            ? recentMessages.map((message, index) => [
                `### ${index + 1}. ${message.role} / ${timeLabel(message.at)}`,
                message.audioUrl
                    ? `Voice message${message.audioSeconds ? ` (${message.audioSeconds.toFixed(1)}s)` : ""}`
                    : message.text
            ].join("\n")).join("\n\n")
            : "No browser-visible chat messages.";

        const changedMemoryRows = memoryRows.filter((row) => row.previous !== undefined && row.previous !== row.content);
        const failedMemoryRows = memoryRows.filter((row) => row.previous === undefined && row.summary === "Load failed during report capture.");
        const memoryLines = [...changedMemoryRows, ...failedMemoryRows].map((row) => [
            `### ${row.key}.md`,
            `Summary: ${row.summary}`,
            row.previous !== undefined && row.previous !== row.content
                ? `\nBefore:\n\`\`\`md\n${row.previous}\n\`\`\`\n\nAfter:\n\`\`\`md\n${row.content}\n\`\`\``
                : `\n\`\`\`text\n${row.content}\n\`\`\``
        ].join("\n")).join("\n\n") || (events.some(event => event.kind === "memory.changed")
            ? "Earlier memory changes are recorded in the event timeline."
            : "No new differences from the last observed memory snapshots.");
        const observedMemoryKeys = memoryRows.map((row) => `${row.key}.md`).join(", ") || "none";

        return [
            "# Antirot Frontend Flow Report",
            "",
            `Created: ${reportCreated}`,
            `Window: ${windowStart} -> ${reportCreated}`,
            `Backend: ${BACKEND_URL}`,
            "User ID: authenticated device account",
            `Device ID: ${window.localStorage.getItem(DEVICE_ID_STORAGE_KEY) ?? "unavailable"}`,
            `Observed memory files: ${observedMemoryKeys}`,
            "",
            "## Current Runtime State",
            "```json",
            normalizeForReport(snapshot),
            "```",
            "",
            "## Backend Diagnostics Summary",
            "```json",
            "null",
            "```",
            "",
            "## Browser Chat Messages",
            chatLines,
            "",
            "## Memory File Observations",
            memoryLines,
            "",
            "## Detailed Event Timeline",
            eventLines
        ].join("\n");
    }

    async function copyTextToClipboard(text: string) {
        if (navigator.clipboard?.writeText) {
            await navigator.clipboard.writeText(text);
            return;
        }
        const textarea = document.createElement("textarea");
        textarea.value = text;
        textarea.setAttribute("readonly", "true");
        textarea.style.position = "fixed";
        textarea.style.left = "-9999px";
        textarea.style.top = "0";
        document.body.appendChild(textarea);
        textarea.focus();
        textarea.select();
        try {
            if (!document.execCommand("copy")) {
                throw new Error("Browser rejected the fallback clipboard copy.");
            }
        } finally {
            document.body.removeChild(textarea);
        }
    }

    async function createReport() {
        if (isReporting) {
            return;
        }
        const signal = conversationSignal();
        const startedAt = new Date();
        recordEvent("button.report", "Report button pressed.");
        setIsReporting(true);
        let reportMarkdown = "";
        setReportStatus("Building report...");
        try {
            const windowStart = reportWindowStartIso(startedAt);
            const memoryRows = await loadReportMemorySnapshots(signal);
            if (signal.aborted) return;
            const windowEvents = reportEventsRef.current.filter(({ at }) => at >= windowStart && at <= startedAt.toISOString());
            reportMarkdown = buildReportMarkdown(windowEvents, memoryRows, startedAt);
            const events = windowEvents.slice(-1000).map(({ at, kind, summary, detail }) => ({
                at, kind, summary, detail
            }));
            // Leave space for the Markdown and envelope under the JSON body limit.
            let eventBytes = 0;
            for (let i = events.length - 1; i >= 0; i--) {
                eventBytes += new Blob([JSON.stringify(events[i])]).size + 1;
                if (eventBytes > 500_000) {
                    events.splice(0, i + 1);
                    break;
                }
            }
            const limited = events.length < windowEvents.length || reportMarkdown.length > 250_000;
            const savedMarkdown = limited
                ? reportMarkdown.slice(0, 249_950).replace(/[\uD800-\uDBFF]$/, "") + "\n[Report limited for server storage.]"
                : reportMarkdown;
            setReportStatus("Saving report to backend...");
            const saved = await labJson<CreateReportResponse>("/v1/reports", {
                method: "POST",
                body: JSON.stringify({
                    deviceId: window.localStorage.getItem(DEVICE_ID_STORAGE_KEY),
                    title: "Frontend lab flow report",
                    windowStart,
                    windowEnd: startedAt.toISOString(),
                    reportMarkdown: savedMarkdown,
                    events
                })
            }, signal);

            if (signal.aborted) return;
            if (!saved?.ok || typeof saved.reportId !== "string" || !saved.reportId) throw new Error("Invalid report save response.");
            for (const row of memoryRows) {
                if (row.summary !== "Load failed during report capture." &&
                    memorySnapshotsRef.current.get(row.key) === row.previous) {
                    trackMemoryObservation(row.key, row.content, "report capture");
                }
            }
            setReportStatus("Copying report to clipboard...");
            try {
                await copyTextToClipboard(reportMarkdown);
                if (signal.aborted) return;
                recordEvent("report.saved", `Report saved and copied. id=${saved.reportId}`);
                setReportStatus(`${limited ? "Full report copied, limited report saved" : "Report copied and saved"}: ${saved.reportId}`);
                pushMessage("system", `Report copied to clipboard and saved as ${saved.reportId}.`);
            } catch (clipboardError) {
                if (signal.aborted) return;
                const copyMessage = clipboardError instanceof Error ? clipboardError.message : "Clipboard copy failed.";
                recordEvent("report.copyFailed", `Report saved but clipboard copy failed. id=${saved.reportId}`, copyMessage);
                setReportStatus(`${limited ? "Limited report" : "Report"} saved as ${saved.reportId}, but clipboard copy failed.`);
                pushMessage("system", `Report saved as ${saved.reportId}, but clipboard copy failed: ${copyMessage}`);
            }
        } catch (error) {
            if (signal.aborted) return;
            const message = error instanceof Error ? error.message : "Report failed";
            recordEvent("report.failed", `Report failed: ${message}`);
            let exportStatus = "";
            if (reportMarkdown) {
                try {
                    await copyTextToClipboard(reportMarkdown);
                    exportStatus = " Report copied to clipboard.";
                } catch (clipboardError) {
                    const reason = clipboardError instanceof Error ? clipboardError.message : "Copy unavailable.";
                    exportStatus = ` Clipboard copy also failed: ${reason}`;
                }
            }
            if (signal.aborted) return;
            setReportStatus(`Report failed: ${message}${exportStatus}`);
            handleError(error, "Report failed");
        } finally {
            if (!signal.aborted) setIsReporting(false);
        }
    }

    const latestCoachText = [...messages].reverse().find((message) => message.role === "coach")?.text ?? "";

    // ─── Render ───────────────────────────────────────────────────

    return (
        <>
            {showNamePrompt ? (
                <div className="name-modal-backdrop">
                    <form className="name-modal" onSubmit={(event) => void submitOnboarding(event)}>
                        <h2>What&apos;s your name?</h2>
                        <p>Your coach needs to know who they&apos;re working with.</p>
                        <input
                            autoFocus
                            value={onboardingName}
                            onChange={(event) => setOnboardingName(event.target.value)}
                            placeholder="Name"
                        />
                        {lastError && <p role="alert">{lastError}</p>}
                        <button className="primary-btn" type="submit" disabled={busy || !onboardingName.trim()}>
                            {busy ? <Loader2 className="spinner" size={16} /> : null}
                            Continue
                        </button>
                    </form>
                </div>
            ) : null}

            <div className="lab-shell">
                {/* ── Left: Chat Panel ────────────────────────────────── */}
                <div className="chat-panel">
                    <div className="chat-header">
                        <span className={`status-dot ${connection}`} />
                        <span className="chat-header-title">Antirot Lab</span>
                        <span className={`state-pill${stateName === "working" ? " active" : ""}`}>
                            {stateName}
                        </span>
                        <div className="chat-header-actions">
                            {browserReady && testMode !== "ok" ? (
                                <a className="ghost-btn" href="#google-login" onClick={() => {
                                    setOpenSections((current) => ({ ...current, google: true }));
                                }}>
                                    Sign in
                                </a>
                            ) : null}
                            <button
                                className="icon-btn"
                                type="button"
                                onClick={() => void speakText(latestCoachText)}
                                disabled={!latestCoachText}
                                title="Speak last reply"
                            >
                                <Volume2 size={16} />
                            </button>
                            <button
                                className="icon-btn"
                                type="button"
                                onClick={() => void resetBrowserConversation()}
                                title="Reset conversation"
                            >
                                <Trash2 size={16} />
                            </button>
                            <button
                                className="icon-btn"
                                type="button"
                                onClick={() => void bootLab()}
                                title="Refresh"
                            >
                                <RefreshCw size={16} />
                            </button>
                        </div>
                    </div>

                    <div className="chat-log" ref={chatLogRef}>
                        {messages.map((message) => (
                            <div className={`message ${message.role}`} key={message.id}>
                                {message.audioUrl ? (
                                    <div>
                                        <button
                                            className="message-audio-btn"
                                            type="button"
                                            onClick={() => message.audioUrl && void playVoiceMessage(message.audioUrl)}
                                        >
                                            <Volume2 size={14} />
                                            Voice ({message.audioSeconds ? `${message.audioSeconds.toFixed(1)}s` : "audio"})
                                        </button>
                                    </div>
                                ) : (
                                    <p>{message.text}</p>
                                )}
                                <span className="message-time">
                                    {message.role === "coach" ? "Antirot" : message.role} · {timeLabel(message.at)}
                                </span>
                            </div>
                        ))}
                    </div>

                    {sessionAction ? (
                        <div className="quick-actions">
                            <button
                                className="quick-chip"
                                type="button"
                                onClick={() => void sendStateAction(sessionAction)}
                                disabled={busy || testMode !== "ok"}
                            >
                                {sessionAction.label}
                            </button>
                        </div>
                    ) : null}

                    {recording || speechInFlightRef.current > 0 ? (
                        <div className="composer-hint">{speechStatus}</div>
                    ) : null}

                    <form className="composer" onSubmit={(event) => void handleSubmit(event)}>
                        <button
                            className={`composer-mic${recording ? " recording" : ""}`}
                            type="button"
                            onClick={() => void (recording ? stopRecording() : startRecording())}
                            disabled={testMode !== "ok"}
                            aria-label={recording ? "Stop recording" : "Start recording"}
                        >
                            {recording ? <Square size={20} /> : <Mic size={20} />}
                        </button>
                        <input
                            className="composer-input"
                            value={draft}
                            onChange={(event) => setDraft(event.target.value)}
                            placeholder="Type..."
                        />
                        <button
                            className="composer-send"
                            type="submit"
                            disabled={testMode !== "ok" || busy || !draft.trim()}
                        >
                            {busy ? <Loader2 className="spinner" size={16} /> : <Send size={16} />}
                        </button>
                    </form>
                </div>

                {/* ── Right: Side Panel ───────────────────────────────── */}
                <div className="side-panel">
                    {/* Controls */}
                    <div className="panel-section">
                        {sectionHeader("controls", "Lab Controls")}
                        {openSections.controls ? (
                            <div className="panel-section-body">
                                <div className="lab-controls">
                                    <span className={`state-pill${connection === "ok" ? " active" : ""}`}>
                                        <span className={`status-dot ${connection}`} />
                                        Backend: {connection}
                                    </span>
                                    <span className={`state-pill${testMode === "ok" ? " active" : ""}`}>
                                        <span className={`status-dot ${testMode}`} />
                                        Fixture: {testMode}
                                    </span>
                                </div>
                                <div style={{ marginTop: 12 }}>
                                    <div className="toggle-row">
                                        <span className="toggle-label">Auto-play coach replies</span>
                                        <label className="toggle-switch">
                                            <input
                                                type="checkbox"
                                                checked={autoSpeak}
                                                onChange={(event) => {
                                                    autoSpeakRef.current = event.target.checked;
                                                    setAutoSpeak(event.target.checked);
                                                }}
                                            />
                                            <span className="toggle-track" />
                                        </label>
                                    </div>
                                </div>
                                {lastError ? <div className="error-box" style={{ marginTop: 12 }}>{lastError}</div> : null}
                            </div>
                        ) : null}
                    </div>

                    {/* Memory */}
                    <div className="panel-section">
                        {sectionHeader("memory", "Memory")}
                        {openSections.memory ? (
                            <div className="panel-section-body">
                                <div className="memory-tabs">
                                    {memoryTabs.map((tab) => (
                                        <button
                                            className={`memory-tab${memoryKey === tab.key ? " active" : ""}`}
                                            key={tab.key}
                                            type="button"
                                            disabled={testMode !== "ok"}
                                            onClick={() => selectMemory(tab.key)}
                                        >
                                            {tab.label}
                                        </button>
                                    ))}
                                </div>
                                <pre className="memory-content">{memoryContent}</pre>
                            </div>
                        ) : null}
                    </div>

                    {/* Alarms */}
                    <div className="panel-section">
                        {sectionHeader("alarms", "Pending Alarms")}
                        {openSections.alarms ? (
                            <div className="panel-section-body">
                                {visiblePendingAlarms.length === 0 ? (
                                    <p className="empty-text">No pending alarms</p>
                                ) : (
                                    <div className="alarm-list">
                                        {visiblePendingAlarms.map((alarm) => (
                                            <div className="alarm-row" key={alarm.id}>
                                                <span className={`alarm-dot ${alarm.severity}`} />
                                                <span className="alarm-title">{alarm.title ?? alarm.kind}</span>
                                                <span className="alarm-time">{formatAlarmTime(alarm)}</span>
                                                <div className="alarm-actions">
                                                    <button className="alarm-action-btn" type="button" onClick={() => void acknowledgeAlarm(alarm.id, "ack")}>Ack</button>
                                                    <button className="alarm-action-btn" type="button" onClick={() => void acknowledgeAlarm(alarm.id, "snooze")}>Snz</button>
                                                    <button className="alarm-action-btn" type="button" onClick={() => void acknowledgeAlarm(alarm.id, "clear")}>Clr</button>
                                                </div>
                                            </div>
                                        ))}
                                    </div>
                                )}
                            </div>
                        ) : null}
                    </div>

                    {/* Diagnostics */}
                    <div className="panel-section">
                        {sectionHeader("diagnostics", "Diagnostics")}
                        {openSections.diagnostics ? (
                            <div className="panel-section-body">
                                <div className="diagnostics-grid">
                                    <div className="diag-item">
                                        <div className="diag-label">State</div>
                                        <div className="diag-value">{stateName}</div>
                                    </div>
                                    <div className="diag-item">
                                        <div className="diag-label">Source</div>
                                        <div className="diag-value">{stateSource}</div>
                                    </div>
                                    {["Provider", "Model", "Prompt", "Tools", "Memory", "Sleep"].map((label) => (
                                        <div className="diag-item" key={label}>
                                            <div className="diag-label">{label}</div>
                                            <div className="diag-value">-</div>
                                        </div>
                                    ))}
                                </div>
                            </div>
                        ) : null}
                    </div>

                    {/* Google */}
                    <div className="panel-section" id="google-login">
                        {sectionHeader("google", "Google Login Test")}
                        {openSections.google ? (
                            <div className="panel-section-body">
                                <div className="google-section">
                                    <div ref={googleButtonRef} />
                                    <p className="google-status">{googleStatus}</p>
                                    <pre className="google-result">{googleResult}</pre>
                                </div>
                            </div>
                        ) : null}
                    </div>

                    {/* Report */}
                    <div className="panel-section">
                        {sectionHeader("report", "Session Report")}
                        {openSections.report ? (
                            <div className="panel-section-body">
                                <div className="report-section">
                                    <p className="report-status">{reportStatus}</p>
                                    <button
                                        className="primary-btn"
                                        type="button"
                                        disabled={testMode !== "ok" || isReporting}
                                        onClick={() => void createReport()}
                                    >
                                        {isReporting ? <Loader2 className="spinner" size={14} /> : <ClipboardList size={14} />}
                                        {" "}Generate Report
                                    </button>
                                </div>
                            </div>
                        ) : null}
                    </div>
                </div>
            </div>
        </>
    );
}

// ─── Helper Components ────────────────────────────────────────────

function collapsePendingAlarmsToNextReminder(alarms: PendingAlarm[]) {
    const nextByReminder = new Map<string, PendingAlarm>();
    for (const alarm of alarms) {
        const key = alarmReminderKey(alarm);
        const current = nextByReminder.get(key);
        if (!current || alarmFireTime(alarm) < alarmFireTime(current)) {
            nextByReminder.set(key, alarm);
        }
    }

    return Array.from(nextByReminder.values()).sort((a, b) => alarmFireTime(a) - alarmFireTime(b));
}

function alarmReminderKey(alarm: PendingAlarm) {
    if (alarm.seriesId) return alarm.seriesId;
    return [
        alarm.kind,
        alarm.title ?? "",
        alarm.message ?? ""
    ].join("|");
}

function alarmFireTime(alarm: PendingAlarm) {
    const raw = alarm.fire_at ?? alarm.fireAt;
    if (!raw) {
        return Number.MAX_SAFE_INTEGER;
    }
    const value = new Date(raw).getTime();
    return Number.isNaN(value) ? Number.MAX_SAFE_INTEGER : value;
}

function formatAlarmTime(alarm: PendingAlarm) {
    const raw = alarm.fire_at ?? alarm.fireAt;
    if (!raw) {
        return "unscheduled";
    }
    return new Date(raw).toLocaleTimeString([], {
        hour: "2-digit",
        minute: "2-digit",
        second: "2-digit"
    });
}
