import test from "node:test";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { fileURLToPath } from "node:url";
import { dirname, resolve } from "node:path";

import {
    BUNDLED_XMUSIC_APP_ID,
    canonicalActivityAppId,
    filterActivities,
    isGenuineCustomStatus,
    resolvePolicy,
    shouldKeepActivity,
    validatePrefAppId,
} from "../policy.js";

const here = dirname(fileURLToPath(import.meta.url));
const vectors = JSON.parse(
    readFileSync(resolve(here, "../../../spec/activity-filter-vectors.v1.json"), "utf8"),
);

test("vector metadata matches policy constants", () => {
    assert.equal(vectors.version, 1);
    assert.equal(BUNDLED_XMUSIC_APP_ID, vectors.bundledAppId);
});

test("preference id validation vectors", () => {
    for (const row of vectors.prefValidation) {
        const got = validatePrefAppId(row.raw);
        assert.equal(got.ok, row.ok, `raw=${JSON.stringify(row.raw)}`);
        if (row.ok) assert.equal(got.id, row.id, `raw=${JSON.stringify(row.raw)}`);
        else assert.equal(got.id, null);
    }
    assert.equal(validatePrefAppId(1576693200893120772).ok, false);
    assert.equal(validatePrefAppId(null).ok, false);
    assert.equal(validatePrefAppId(undefined).ok, false);
    assert.equal(validatePrefAppId(" \t 123 \r\n ").id, "123");
});

test("activity application id canonicalization vectors", () => {
    for (const row of vectors.activityCanonical) {
        const got = canonicalActivityAppId(row.activityId);
        if (row.ok) assert.equal(got, row.id, `activityId=${JSON.stringify(row.activityId)}`);
        else assert.equal(got, null, `activityId=${JSON.stringify(row.activityId)}`);
    }
    assert.equal(canonicalActivityAppId(1n), "1");
    assert.equal(canonicalActivityAppId(18446744073709551615n), "18446744073709551615");
    assert.equal(canonicalActivityAppId(0n), null);
    assert.equal(canonicalActivityAppId(18446744073709551616n), null);
    assert.equal(canonicalActivityAppId(true), null);
});

test("genuine custom status vs spoofed", () => {
    assert.equal(isGenuineCustomStatus({ type: 4, id: "custom", name: "Custom Status" }), true);
    assert.equal(isGenuineCustomStatus({ type: 4, id: "custom", application_id: "1" }), false);
    assert.equal(isGenuineCustomStatus({ type: 4, name: "Other" }), false);
    assert.equal(isGenuineCustomStatus({ type: "4", id: "custom" }), false);
    assert.equal(isGenuineCustomStatus(null), false);
});

test("filter activity vectors and idempotency", () => {
    for (const c of vectors.cases) {
        const policy = resolvePolicy({
            allowedAppId: c.allowedAppId,
            keepCustomStatus: c.keepCustomStatus,
        });
        const input = structuredClone(c.activities);
        const snapshot = structuredClone(input);
        const result = filterActivities(input, policy);
        assert.equal(result.ok, true, c.name);
        assert.deepEqual(input, snapshot, `input mutated: ${c.name}`);
        assert.deepEqual(result.activities, c.expected.map(i => c.activities[i]), c.name);
        assert.equal(result.after, c.expected.length, c.name);
        const second = filterActivities(result.activities, policy);
        assert.equal(second.changed, false, `not idempotent: ${c.name}`);
        assert.deepEqual(second.activities, result.activities, `not idempotent: ${c.name}`);
    }
});

test("invalid outer value is returned safely without mutation", () => {
    const policy = resolvePolicy({ allowedAppId: BUNDLED_XMUSIC_APP_ID, keepCustomStatus: true });
    const result = filterActivities({ not: "a list" }, policy);
    assert.equal(result.ok, false);
    assert.equal(result.changed, false);
    assert.deepEqual(result.activities, { not: "a list" });
    assert.equal(result.before, 0);
    assert.equal(result.after, 0);
});

test("invalid pref falls back to default keepCustomStatus and blocks listening", () => {
    const policy = resolvePolicy({ allowedAppId: "not-an-id", keepCustomStatus: "yes" });
    assert.deepEqual(policy, { validId: false, effectiveId: null, keepCustomStatus: true });
    assert.equal(shouldKeepActivity({ type: 2, application_id: BUNDLED_XMUSIC_APP_ID }, policy), false);
    assert.equal(shouldKeepActivity({ type: 4, id: "custom" }, policy), true);
});
