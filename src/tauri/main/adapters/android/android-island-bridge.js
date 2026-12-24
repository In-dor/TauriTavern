// @ts-check

export const ANDROID_GENERATION_BRIDGE_NAME = 'TauriTavernAndroidAiBridge';

/**
 * @typedef {{
 *   isAndroid: boolean;
 *   sdkInt: number;
 *   isXiaomi: boolean;
 *   isHyperOsIsland: boolean;
 *   osVersionName: string;
 *   focusProtocol: number;
 *   supportsLiveUpdates: boolean;
 *   canPostPromotedNotifications: boolean;
 *   notificationsEnabled: boolean;
 * }} AndroidIslandStatus
 */

/**
 * @param {unknown} raw
 * @returns {AndroidIslandStatus | null}
 */
export function parseAndroidIslandStatus(raw) {
    let parsed = raw;
    if (typeof raw === 'string') {
        const trimmed = raw.trim();
        if (!trimmed) {
            return null;
        }
        try {
            parsed = JSON.parse(trimmed);
        } catch {
            return null;
        }
    }

    if (!parsed || typeof parsed !== 'object' || Array.isArray(parsed)) {
        return null;
    }

    const record = /** @type {Record<string, unknown>} */ (parsed);
    const sdkInt = Number(record.sdkInt);
    const focusProtocol = Number(record.focusProtocol);

    return {
        isAndroid: Boolean(record.isAndroid),
        sdkInt: Number.isFinite(sdkInt) && sdkInt >= 0 ? Math.trunc(sdkInt) : 0,
        isXiaomi: Boolean(record.isXiaomi),
        isHyperOsIsland: Boolean(record.isHyperOsIsland),
        osVersionName: typeof record.osVersionName === 'string' ? record.osVersionName.trim() : '',
        focusProtocol: Number.isFinite(focusProtocol) && focusProtocol >= 0 ? Math.trunc(focusProtocol) : 0,
        supportsLiveUpdates: Boolean(record.supportsLiveUpdates),
        canPostPromotedNotifications: Boolean(record.canPostPromotedNotifications),
        notificationsEnabled: Boolean(record.notificationsEnabled),
    };
}

/**
 * Wraps the Android WebView `@JavascriptInterface` bridge (`TauriTavernAndroidAiBridge`)
 * using strict feature detection on the injected host global.
 *
 * @param {{
 *   host?: Record<string, any> | undefined;
 *   bridgeName?: string | undefined;
 * }} [deps]
 */
export function createAndroidIslandBridge({
    host = /** @type {Record<string, any>} */ (typeof window !== 'undefined' ? window : globalThis),
    bridgeName = ANDROID_GENERATION_BRIDGE_NAME,
} = {}) {
    const name = String(bridgeName || '').trim() || ANDROID_GENERATION_BRIDGE_NAME;

    /** @returns {Record<string, any> | null} */
    function getBridge() {
        const candidate = host?.[name];
        return candidate && typeof candidate === 'object' ? candidate : null;
    }

    /**
     * @param {string} methodName
     * @param {...unknown} args
     * @returns {unknown}
     */
    function invokeBridge(methodName, ...args) {
        const bridge = getBridge();
        if (!bridge) {
            return undefined;
        }
        const method = bridge[methodName];
        if (typeof method !== 'function') {
            return undefined;
        }

        try {
            return method.apply(bridge, args);
        } catch (error) {
            console.debug(`Failed to call ${name}.${methodName}:`, error);
            return undefined;
        }
    }

    return {
        /** @returns {boolean} */
        isAvailable() {
            return getBridge() !== null;
        },

        /** @returns {AndroidIslandStatus | null} */
        getStatus() {
            const raw = invokeBridge('getIslandStatusJson');
            return parseAndroidIslandStatus(raw);
        },

        /**
         * @param {string} title
         * @param {string} model
         * @returns {boolean}
         */
        setGenerationMetadata(title, model) {
            const bridge = getBridge();
            if (!bridge || typeof bridge.setGenerationMetadata !== 'function') {
                return false;
            }

            try {
                bridge.setGenerationMetadata(String(title || '').trim(), String(model || '').trim());
                return true;
            } catch (error) {
                console.debug(`Failed to call ${name}.setGenerationMetadata:`, error);
                return false;
            }
        },

        /** @returns {boolean} */
        openPromotedNotificationSettings() {
            return invokeBridge('openPromotedNotificationSettings') === true;
        },

        /** @returns {boolean} */
        openXiaomiAutoStartSettings() {
            return invokeBridge('openXiaomiAutoStartSettings') === true;
        },

        /** @returns {boolean} */
        openXiaomiBatterySettings() {
            return invokeBridge('openXiaomiBatterySettings') === true;
        },
    };
}

/** @returns {AndroidIslandStatus | null} */
export function getAndroidIslandStatus() {
    return createAndroidIslandBridge().getStatus();
}

/** @returns {boolean} */
export function openAndroidPromotedNotificationSettings() {
    return createAndroidIslandBridge().openPromotedNotificationSettings();
}

/** @returns {boolean} */
export function openXiaomiAutoStartSettings() {
    return createAndroidIslandBridge().openXiaomiAutoStartSettings();
}

/** @returns {boolean} */
export function openXiaomiBatterySettings() {
    return createAndroidIslandBridge().openXiaomiBatterySettings();
}
