/**
 * Pure activity filter for the xMusic Only Presence Vencord plugin.
 * Zero dependencies; safe to run under Node and Vencord's bundler.
 */

export const BUNDLED_XMUSIC_APP_ID = "1576693200893120772";
export const MAX_UINT64_STR = "18446744073709551615";
export const MAX_UINT64 = 18446744073709551615n;

const CANONICAL_ID = /^[1-9][0-9]{0,19}$/;

/**
 * Validate the xMusic preference. Only outer ASCII whitespace is trimmed.
 * @param {unknown} raw
 * @returns {{ ok: boolean, id: string | null }}
 */
export function validatePrefAppId(raw) {
    if (typeof raw !== "string") return { ok: false, id: null };
    const trimmed = raw.replace(/^[ \t\r\n]+|[ \t\r\n]+$/g, "");
    if (trimmed === "") return { ok: true, id: BUNDLED_XMUSIC_APP_ID };
    if (!CANONICAL_ID.test(trimmed)) return { ok: false, id: null };
    if (trimmed.length === 20 && trimmed > MAX_UINT64_STR) return { ok: false, id: null };
    return { ok: true, id: trimmed };
}

/**
 * Canonicalize an activity's application_id. Rejects JS numbers because
 * uint64 ids exceed Number.MAX_SAFE_INTEGER.
 * @param {unknown} raw
 * @returns {string | null}
 */
export function canonicalActivityAppId(raw) {
    if (typeof raw === "bigint") {
        return raw >= 1n && raw <= MAX_UINT64 ? raw.toString() : null;
    }
    if (typeof raw !== "string") return null;
    if (!CANONICAL_ID.test(raw)) return null;
    if (raw.length === 20 && raw > MAX_UINT64_STR) return null;
    return raw;
}

/**
 * A genuine Discord Custom Status has type 4, no application_id and the
 * custom-status marker. Spoofed type-4 objects carrying an application_id
 * are not accepted.
 * @param {unknown} item
 */
export function isGenuineCustomStatus(item) {
    if (item === null || typeof item !== "object" || Array.isArray(item)) return false;
    if (item.type !== 4) return false;
    if (item.application_id !== undefined && item.application_id !== null) return false;
    return item.id === "custom" || item.name === "Custom Status";
}

/**
 * @param {{ allowedAppId?: unknown, keepCustomStatus?: unknown }} input
 * @returns {{ validId: boolean, effectiveId: string | null, keepCustomStatus: boolean }}
 */
export function resolvePolicy(input = {}) {
    const id = validatePrefAppId(input.allowedAppId);
    const keep = typeof input.keepCustomStatus === "boolean" ? input.keepCustomStatus : true;
    return {
        validId: id.ok,
        effectiveId: id.ok ? id.id : null,
        keepCustomStatus: keep,
    };
}

/**
 * @param {unknown} item
 * @param {{ validId: boolean, effectiveId: string | null, keepCustomStatus: boolean }} policy
 */
export function shouldKeepActivity(item, policy) {
    if (item === null || typeof item !== "object" || Array.isArray(item)) return false;
    if (!policy || typeof policy !== "object") return false;
    if (isGenuineCustomStatus(item)) return policy.keepCustomStatus === true;
    if (Number.isInteger(item.type) && item.type === 2) {
        if (!policy.validId || typeof policy.effectiveId !== "string") return false;
        return canonicalActivityAppId(item.application_id) === policy.effectiveId;
    }
    return false;
}

/**
 * Returns a new array preserving surviving references and order. Never throws
 * into Discord and never mutates the input list.
 * @param {unknown} list
 * @param {{ validId: boolean, effectiveId: string | null, keepCustomStatus: boolean }} policy
 */
export function filterActivities(list, policy) {
    if (!Array.isArray(list)) {
        return { ok: false, changed: false, activities: list, before: 0, after: 0 };
    }
    let changed = false;
    const kept = [];
    for (const item of list) {
        let keep = false;
        try {
            keep = shouldKeepActivity(item, policy);
        } catch {
            keep = false;
        }
        if (keep) kept.push(item);
        else changed = true;
    }
    return {
        ok: true,
        changed,
        activities: changed ? kept : list,
        before: list.length,
        after: kept.length,
    };
}
