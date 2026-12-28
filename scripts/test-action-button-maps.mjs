import assert from "node:assert/strict";
import fs from "node:fs";

const files = {
    web: fs.readFileSync("apps/frontend/app/page.tsx", "utf8"),
    iosModels: fs.readFileSync("apps/ios/AntirotAlarm/Sources/Models.swift", "utf8"),
    iosPlan: fs.readFileSync("apps/ios/AntirotAlarm/Sources/PlanView.swift", "utf8"),
    android: fs.readFileSync("apps/android/app/src/main/java/com/mehulhere/antirot/CoachQuickAction.java", "utf8")
};

const sheet = fs.readFileSync("apps/ios/AntirotAlarm/Sources/GlassSheet.swift", "utf8");
const home = fs.readFileSync("apps/ios/AntirotAlarm/Sources/HomeView.swift", "utf8");
const tabs = fs.readFileSync("apps/ios/AntirotAlarm/Sources/MainTabView.swift", "utf8");
const collapsed = sheet.match(/private func collapsedContent\([\s\S]*?\n {4}\}/u)?.[0] ?? "";
assert.match(sheet, /if showCollapsedContent \{\s*collapsedContent\(/u);
assert.match(collapsed, /Button \{\s*openSheet\([^)]*\)\s*\} label: \{\s*Text\(/u);
assert.doesNotMatch(collapsed, /\b(?:TextField|TextEditor|SecureField)\b/u);
assert.match(sheet, /if let audioFileURL = message\.audioFileURL \{\s*Button \{\s*onPlayVoiceMessage\(audioFileURL\)\s*\} label: \{\s*Label\(/u);
const header = home.match(/var homeHeader: some View \{[\s\S]*?\n {4}\}/u)?.[0] ?? "";
assert.match(header, /StatePill\(/u);
assert.doesNotMatch(header, /\b(?:Menu|NavigationLink)\b|line\.3\.horizontal/u);
const navigation = tabs.match(/struct MainTabView: View \{[\s\S]*?\n\}/u)?.[0] ?? "";
assert.match(navigation, /\.safeAreaInset\(edge: \.bottom[^)]*\) \{\s*if !navigation\.isAppBarHidden \{\s*appBar/u);
assert.doesNotMatch(navigation, /\.overlay\b[^}]*maxHeight: \.infinity/u);

const expectations = [
    [
        "web session action states",
        files.web.includes(`const sessionActions: Partial<Record<RuntimeStateName, SessionAction>> = {
    idle: {
        label: "Start Work",
        message: "I am ready to work. Start the task we just picked."
    },
    working: {
        label: "Done",
        message: "Done. I finished the current task. Ask me how much of it was actually productive before closing it."
    }
};`) &&
            files.web.includes("sendStateAction(sessionAction)") &&
            files.web.includes("const sessionAction = sessionActions[stateName];")
    ],
    [
        "ios coach quick action states",
        files.iosModels.includes(`switch runtimeState.lowercased() {
        case "idle": return [start]
        case "working": return [done]
        default: return []
        }`)
    ],
    [
        "ios plan state actions",
        files.iosPlan.includes(`private var visibleStateActions: [CoachQuickAction] {
        CoachQuickAction.primary(for: coach.runtimeState)
    }`) &&
            /if !visibleStateActions\.isEmpty \{\s*VStack\([^)]*\) \{\s*ForEach\(visibleStateActions\) \{ action in\s*actionRow\(action\)\s*\}\s*\}/u.test(files.iosPlan) &&
            !files.iosPlan.includes(`planButton("Break"`)
    ],
    [
        "android coach quick action states",
        files.android.includes(`switch (state) {
            case "idle":
                return Collections.singletonList(START);
            case "working":
                return Collections.singletonList(DONE);
            default:
                return Collections.emptyList();
        }`)
    ]
];

const failures = expectations.filter(([, passed]) => !passed);

if (failures.length > 0) {
    console.error("Action button map regression failed:");
    for (const [name] of failures) {
        console.error(`- ${name}`);
    }
    process.exit(1);
}

console.log("Action button maps match idle=start only and working=done only.");
