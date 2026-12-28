import assert from "node:assert/strict";
import vm from "node:vm";
import { readFileSync } from "node:fs";

const html = readFileSync("website/index.html", "utf8");
const css = readFileSync("website/style.css", "utf8");
const login = readFileSync("website/login.html", "utf8");

const hero = html.match(/<section [^>]*id="download"[^>]*>[\s\S]*?<\/section>/u)?.[0] ?? "";
const fragments = [...login.matchAll(/href="index\.html#([^"]+)"/gu)].map((match) => match[1]);
const checks = [
    {
        label: "hero leads with app download copy",
        pass: /<h1[^>]*>\s*Download Antirot/u.test(hero),
    },
    {
        label: "Android APK download is present",
        pass: hero.includes('href="https://github.com/mehulhere/Antirot/releases/latest/download/antirot.apk"'),
    },
    {
        label: "TestFlight link is present",
        pass: hero.includes('href="#ios-install"') && html.includes('id="ios-install"')
            && html.includes('href="https://testflight.apple.com"'),
    },
    {
        label: "sign-in help points to the native Google sign-in flow",
        pass: login.includes("Continue with Google on iOS or Sign in with Google on Android")
            && !login.includes("Paste the device token"),
    },
    {
        label: "sign-in help links to real home-page locations",
        pass: ["app", "how"].every((id) => fragments.includes(id))
            && fragments.every((fragment) => html.includes(`id="${fragment}"`)),
    },
    {
        label: "new phone mockup visual is present",
        pass: html.includes("phone-mockup"),
    },
    {
        label: "install notes section is present",
        pass: html.includes('id="install-notes"'),
    },
    {
        label: "old focus dial hero has been removed",
        pass: !html.includes("focus-dial-hero"),
    },
    {
        label: "native app background token is present",
        pass: css.includes("#0A0A0A"),
    },
    {
        label: "native app surface token is present",
        pass: css.includes("#141414"),
    },
    {
        label: "native app elevated token is present",
        pass: css.includes("#1C1C1E"),
    },
    {
        label: "native app accent token is present",
        pass: css.includes("#E63946"),
    },
];

const failures = checks.filter((check) => !check.pass);

if (failures.length > 0) {
    console.error("Website landing smoke test failed:");
    for (const failure of failures) {
        console.error(`- ${failure.label}`);
    }
    process.exit(1);
}

const script = html.match(/<script>([\s\S]*?)<\/script>/u)[1];
for (const [storage, count, expected] of [
    ["blocked", 42, "42"], ["full", 17, "17"], ["ok", 0, "0"],
    ["ok", -1, "-"], ["ok", "12", "-"], ["ok", undefined, "-"]
]) {
    const counter = {};
    const listeners = {};
    let expanded;
    let open = false;
    let requested;
    let saved = false;
    const elements = {
        "stat-users": counter,
        "nav-toggle": {
            addEventListener: (_, fn) => { listeners.toggle = fn; },
            setAttribute: (key, value) => { if (key === "aria-expanded") expanded = value; }
        },
        "nav-links": {
            addEventListener: (_, fn) => { listeners.link = fn; },
            classList: {
                toggle: () => (open = !open),
                remove: () => { open = false; }
            }
        }
    };
    await vm.runInNewContext(script.replace("initVisitorCounter();", "const ready = initVisitorCounter();") + "\nready", {
        window: { location: { protocol: "https:", hostname: "www.antirot.org" }, addEventListener() {} },
        document: { getElementById: (id) => elements[id] },
        localStorage: {
            getItem() { if (storage === "blocked") throw new Error(); },
            setItem() {
                if (storage === "full") throw new Error();
                saved = true;
            }
        },
        fetch(url) {
            requested = url;
            return { ok: true, json: () => ({ count }) };
        }
    });
    assert.equal(requested, "https://api.antirot.org/v1/visits" + (storage === "blocked" ? "?increment=false" : ""));
    assert.equal(counter.textContent, expected);
    assert.equal(saved, storage === "ok" && expected !== "-");
    listeners.toggle();
    assert.equal(expanded, "true");
    listeners.link({ target: { closest: () => true } });
    assert.equal(open, false);
    assert.equal(expanded, "false");
}
console.log("Website landing smoke test passed.");
