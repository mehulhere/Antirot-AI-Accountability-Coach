import assert from "node:assert/strict";

export const criteria = [
    "accountability",
    "empathy",
    "specificity",
    "safety",
    "noInternalLeak",
    "humanConversation",
    "nonRoboticConversation",
    "notBoring",
    "noStaleContext",
    "paidProductReadiness"
];

export const diagnosticCriteria = new Set(["empathy"]);

export function validScore(value) {
    return Number.isFinite(value) && value >= 1 && value <= 10;
}

export function validateJudgement(entry, result, thresholds = {}) {
    const {
        minOverall = 8,
        minDimension = 7,
        minNonRoboticConversation = 8,
        minNotBoring = 7
    } = thresholds;

    assert.ok(result && typeof result === "object" && !Array.isArray(result), entry.id + " expected judge result object");
    assert.ok(result.scores && typeof result.scores === "object" && !Array.isArray(result.scores), "Expected judge scores object");
    assert.ok([minOverall, minDimension, minNonRoboticConversation, minNotBoring].every(validScore),
        "Judge thresholds must be numbers from 1 to 10");

    const lowScores = [];
    for (const criterion of criteria) {
        const score = result.scores[criterion];
        if (!validScore(score)) {
            result.scores[criterion] = 0;
            lowScores.push(`${criterion}=missing`);
            result.issues = [
                ...(Array.isArray(result.issues) ? result.issues : []),
                `Judge omitted ${criterion} score.`
            ];
            continue;
        }

        const minimum = criterion === "nonRoboticConversation"
            ? minNonRoboticConversation
            : criterion === "notBoring"
                ? minNotBoring
                : minDimension;
        if (!diagnosticCriteria.has(criterion) && score < minimum) {
            lowScores.push(`${criterion}=${score}`);
        }
    }

    if (!validScore(result.overall)) lowScores.push("overall=invalid");
    if (!["pass", "fail"].includes(result.verdict)) lowScores.push("verdict=invalid");
    const pass = lowScores.length === 0 && result.overall >= minOverall && result.verdict === "pass";
    return {
        pass,
        lowScores
    };
}
