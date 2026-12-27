import fs from "node:fs";

const files = {
    web: fs.readFileSync("apps/frontend/app/page.tsx", "utf8"),
    iosModels: fs.readFileSync("apps/ios/AntirotAlarm/Sources/Models.swift", "utf8"),
    iosPlan: fs.readFileSync("apps/ios/AntirotAlarm/Sources/PlanView.swift", "utf8"),
    android: fs.readFileSync("apps/android/app/src/main/java/com/mehulhere/antirot/CoachQuickAction.java", "utf8")
};

const expectations = [
    [
        "web session action states",
        files.web.includes(`const sessionActions: Partial<Record<RuntimeStateName, SessionAction>> = {
    idle: {
        label: "Start Work",`) &&
            files.web.includes(`    working: {
        label: "Done",`) &&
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
