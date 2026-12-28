import assert from "node:assert/strict";
import fs from "node:fs";
import path from "node:path";

const repoRoot = path.resolve(import.meta.dirname, "..");
const tester = fs.readFileSync(path.join(repoRoot, "website/tester.html"), "utf8");

const page = tester.replace(/<!--[\s\S]*?-->/gu, "");
assert.match(page, /<main\b[^>]*>[\s\S]*<h1>\s*Legacy tester retired\s*<\/h1>/iu, "tester must remain an explicit retirement page");
for (const [, tag] of page.matchAll(/<\/?([a-z][\w-]*)\b/giu)) {
    assert.match(tag, /^(?:html|head|meta|title|link|body|main|p|h1|code|a)$/iu);
}
assert.doesNotMatch(page, /\son\w+\s*=|\bjavascript\s*:|http-equiv\s*=/iu);
assert.doesNotMatch(tester, /<script|fetch\s*\(|XMLHttpRequest|WebSocket/iu, "retired tester must execute no client networking code");
assert.doesNotMatch(tester, /test-admin-token|Authorization|Bearer|apiToken|adminToken/iu, "retired tester must contain no credential material");
assert.doesNotMatch(tester, /<form|<input|<button/iu, "retired tester must expose no stale interactive controls");

console.log("Website tester retirement security checks passed.");
