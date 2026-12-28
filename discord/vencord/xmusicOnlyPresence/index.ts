/*
 * xMusic Only Presence — Vencord userplugin.
 * Local-store activity filter only: no Gateway/network frame patching.
 */

import { definePluginSettings } from "@api/Settings";
import definePlugin, { OptionType } from "@utils/types";
import { Logger } from "@utils/Logger";
import { filterActivities, resolvePolicy, type ActivityPolicy } from "./policy.js";

const logger = new Logger("XMusicOnlyPresence");

const settings = definePluginSettings({
    allowedAppId: {
        type: OptionType.STRING,
        description: "xMusic Discord application ID. Leave empty for the bundled ID. Applied live on the next activity update; reload Discord if an old activity remains visible.",
        default: "1576693200893120772",
        restartNeeded: false,
    },
    keepCustomStatus: {
        type: OptionType.BOOLEAN,
        description: "Keep Discord Custom Status visible alongside xMusic. Does not edit or delete the saved status.",
        default: true,
        restartNeeded: false,
    },
    debug: {
        type: OptionType.BOOLEAN,
        description: "Log only activity counts and policy validity (never track titles, user data or tokens).",
        default: false,
        restartNeeded: false,
    },
});

let active = false;

function currentPolicy(): ActivityPolicy {
    const s = settings.store;
    return resolvePolicy({
        allowedAppId: s.allowedAppId,
        keepCustomStatus: s.keepCustomStatus,
    });
}

function filterList(list: unknown): unknown {
    if (!active) return list;
    try {
        const policy = currentPolicy();
        if (!policy.validId) {
            logger.warn("XMusicOnlyPresence: allowedAppId is invalid; Listening entries are blocked until it is fixed.");
        }
        const result = filterActivities(list, policy);
        if (!result.ok) return list;
        if (result.changed && settings.store.debug) {
            logger.info(`activities ${result.before} -> ${result.after}`);
        }
        return result.activities;
    } catch {
        return list;
    }
}

export default definePlugin({
    name: "XMusicOnlyPresence",
    authors: [{ name: "xMusic", id: 0n }],
    description: "Shows only xMusic Listening activity (and optional Custom Status), hiding games, Spotify and other local activities.",
    tags: ["Activity", "Privacy"],
    settings,

    patches: [
        {
            find: '"LocalActivityStore"',
            replacement: [
                {
                    // Same local-store hook shape as Vencord IgnoreActivities. If Discord changes
                    // this bundle, Vencord reports a failed patch and Discord keeps working.
                    match: /\.LISTENING.+?([,:])(?=!?\i\(\)\(\i,\i\))(?<=(\i)\.push.+?)/,
                    replace: (m, commaOrSemiColon, activities) =>
                        `${m}${activities}=$self.filterLocalActivities(${activities})${commaOrSemiColon}`,
                },
            ],
        },
        {
            find: '"ActivityTrackingStore"',
            replacement: {
                match: /getVisibleRunningGames\(\).+?;(?=for)(?<=(\i)=\i\.\i\.getVisibleRunningGames.+?)/,
                replace: (m, runningGames) => `${m}${runningGames}=$self.filterRunningGames(${runningGames});`,
            },
        },
    ],

    start() {
        active = true;
    },

    stop() {
        active = false;
    },

    filterLocalActivities(list: unknown) {
        return filterList(list);
    },

    filterRunningGames(list: unknown) {
        if (!active) return list;
        try {
            // Detected games are Playing (type 0), never xMusic Listening; hide them while active.
            return Array.isArray(list) && list.length > 0 ? [] : list;
        } catch {
            return list;
        }
    },

    // Exported for diagnostics/tests only; not a public extension API.
    __policy: currentPolicy,
});
