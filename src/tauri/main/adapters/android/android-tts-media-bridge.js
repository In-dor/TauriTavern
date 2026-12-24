// @ts-check

export const ANDROID_TTS_MEDIA_BRIDGE_NAME = 'TauriTavernAndroidTtsBridge';
export const TTS_MEDIA_CONTROL_GLOBAL = '__TAURITAVERN_TTS_MEDIA_CONTROL__';

/**
 * @typedef {'playing' | 'paused' | 'stopped'} TtsPlaybackState
 * @typedef {'play' | 'pause' | 'stop'} TtsMediaControlAction
 *
 * @typedef {{
 *   state: TtsPlaybackState;
 *   title: string;
 *   artist?: string | undefined;
 *   positionMs?: number | undefined;
 *   durationMs?: number | undefined;
 *   canPause?: boolean | undefined;
 * }} TtsPlaybackPayload
 *
 * @typedef {{
 *   onPlay?: (() => void) | undefined;
 *   onPause?: (() => void) | undefined;
 *   onStop?: (() => void) | undefined;
 * }} TtsMediaControlHandlers
 */

/**
 * @param {unknown} value
 * @returns {number}
 */
function normalizePositionMs(value) {
    const num = Number(value);
    if (!Number.isFinite(num) || num < 0) {
        return 0;
    }
    return Math.trunc(num);
}

/**
 * @param {unknown} value
 * @returns {number}
 */
function normalizeDurationMs(value) {
    const num = Number(value);
    if (!Number.isFinite(num) || num <= 0) {
        return -1;
    }
    return Math.trunc(num);
}

/**
 * Bridges SillyTavern TTS playback to both standard `navigator.mediaSession` and the
 * native Android `TauriTavernAndroidTtsBridge` (framework `MediaSession` + `MediaStyle`
 * for Lock Screen & Xiaomi 妙播 controls).
 *
 * @param {{
 *   host?: Record<string, any> | undefined;
 *   bridgeName?: string | undefined;
 *   mediaSession?: MediaSession | null | undefined;
 * }} [deps]
 */
export function createTtsMediaBridge({
    host = /** @type {Record<string, any>} */ (typeof window !== 'undefined' ? window : globalThis),
    bridgeName = ANDROID_TTS_MEDIA_BRIDGE_NAME,
    mediaSession = typeof navigator !== 'undefined' ? navigator.mediaSession ?? null : null,
} = {}) {
    const name = String(bridgeName || '').trim() || ANDROID_TTS_MEDIA_BRIDGE_NAME;
    /** @type {TtsMediaControlHandlers} */
    let activeHandlers = {};

    /** @returns {Record<string, any> | null} */
    function getNativeBridge() {
        const candidate = host?.[name];
        return candidate && typeof candidate === 'object' ? candidate : null;
    }

    /**
     * @param {unknown} action
     * @returns {boolean}
     */
    function handleControlAction(action) {
        const normalized = String(action || '').trim().toLowerCase();
        try {
            if (normalized === 'play' && typeof activeHandlers.onPlay === 'function') {
                activeHandlers.onPlay();
                return true;
            }
            if (normalized === 'pause' && typeof activeHandlers.onPause === 'function') {
                activeHandlers.onPause();
                return true;
            }
            if (normalized === 'stop' && typeof activeHandlers.onStop === 'function') {
                activeHandlers.onStop();
                return true;
            }
        } catch (error) {
            console.debug(`TTS media control handler failed (${normalized}):`, error);
        }
        return false;
    }

    /**
     * @param {MediaSessionAction} action
     * @param {MediaSessionActionHandler | null} handler
     */
    function setWebActionHandler(action, handler) {
        if (!mediaSession || typeof mediaSession.setActionHandler !== 'function') {
            return;
        }
        try {
            mediaSession.setActionHandler(action, handler);
        } catch {
            // Some WebViews do not support every MediaSession action.
        }
    }

    /**
     * @param {TtsMediaControlHandlers} handlers
     */
    function setControlHandlers(handlers) {
        activeHandlers = handlers || {};
        host[TTS_MEDIA_CONTROL_GLOBAL] = (/** @type {unknown} */ action) => handleControlAction(action);

        setWebActionHandler('play', activeHandlers.onPlay ? () => { handleControlAction('play'); } : null);
        setWebActionHandler('pause', activeHandlers.onPause ? () => { handleControlAction('pause'); } : null);
        setWebActionHandler('stop', activeHandlers.onStop ? () => { handleControlAction('stop'); } : null);
    }

    /** @returns {boolean} */
    function stopPlayback() {
        if (mediaSession) {
            try {
                mediaSession.playbackState = 'none';
                mediaSession.metadata = null;
            } catch {
                // Ignore WebView MediaSession cleanup issues.
            }
        }

        const nativeBridge = getNativeBridge();
        if (nativeBridge && typeof nativeBridge.stopPlayback === 'function') {
            try {
                nativeBridge.stopPlayback();
                return true;
            } catch (error) {
                console.debug(`Failed to call ${name}.stopPlayback:`, error);
            }
        }
        return false;
    }

    /**
     * @param {TtsPlaybackPayload} payload
     * @returns {boolean}
     */
    function updatePlayback(payload) {
        const state = payload?.state;
        if (state === 'stopped') {
            return stopPlayback();
        }
        if (state !== 'playing' && state !== 'paused') {
            return false;
        }

        const title = String(payload.title || '').trim() || 'TauriTavern TTS';
        const artist = String(payload.artist || '').trim() || 'TauriTavern TTS';
        const positionMs = normalizePositionMs(payload.positionMs);
        const durationMs = normalizeDurationMs(payload.durationMs);
        const canPause = payload.canPause !== false;

        if (mediaSession) {
            try {
                const MetadataCtor = host?.MediaMetadata ?? globalThis.MediaMetadata;
                if (typeof MetadataCtor === 'function') {
                    mediaSession.metadata = new MetadataCtor({
                        title,
                        artist,
                        album: 'TauriTavern',
                    });
                }
                mediaSession.playbackState = state;
                if (durationMs > 0 && typeof mediaSession.setPositionState === 'function') {
                    mediaSession.setPositionState({
                        duration: durationMs / 1000,
                        position: Math.min(positionMs, durationMs) / 1000,
                        playbackRate: state === 'playing' ? 1 : 0,
                    });
                }
            } catch {
                // Ignore WebView MediaSession metadata/position errors.
            }
        }

        const nativeBridge = getNativeBridge();
        if (nativeBridge && typeof nativeBridge.updatePlayback === 'function') {
            try {
                nativeBridge.updatePlayback(state, title, artist, positionMs, durationMs, canPause);
                return true;
            } catch (error) {
                console.debug(`Failed to call ${name}.updatePlayback:`, error);
            }
        }
        return false;
    }

    function dispose() {
        activeHandlers = {};
        if (host[TTS_MEDIA_CONTROL_GLOBAL]) {
            delete host[TTS_MEDIA_CONTROL_GLOBAL];
        }
        setWebActionHandler('play', null);
        setWebActionHandler('pause', null);
        setWebActionHandler('stop', null);
    }

    return {
        /** @returns {boolean} */
        hasNativeBridge() {
            return getNativeBridge() !== null;
        },
        setControlHandlers,
        updatePlayback,
        stopPlayback,
        dispose,
    };
}
