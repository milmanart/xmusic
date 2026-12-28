export declare const BUNDLED_XMUSIC_APP_ID: string;
export declare const MAX_UINT64_STR: string;
export declare const MAX_UINT64: bigint;

export interface AppIdValidation {
    ok: boolean;
    id: string | null;
}

export interface ActivityPolicy {
    validId: boolean;
    effectiveId: string | null;
    keepCustomStatus: boolean;
}

export interface FilterResult<T = unknown> {
    ok: boolean;
    changed: boolean;
    activities: T[] | unknown;
    before: number;
    after: number;
}

export declare function validatePrefAppId(raw: unknown): AppIdValidation;
export declare function canonicalActivityAppId(raw: unknown): string | null;
export declare function isGenuineCustomStatus(item: unknown): boolean;
export declare function resolvePolicy(input?: {
    allowedAppId?: unknown;
    keepCustomStatus?: unknown;
}): ActivityPolicy;
export declare function shouldKeepActivity(item: unknown, policy: ActivityPolicy): boolean;
export declare function filterActivities<T = unknown>(list: unknown, policy: ActivityPolicy): FilterResult<T>;
