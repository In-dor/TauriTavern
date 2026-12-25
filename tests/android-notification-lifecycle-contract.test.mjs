import test from 'node:test';
import assert from 'node:assert/strict';

import { createAndroidIslandBridge } from '../src/tauri/main/adapters/android/android-island-bridge.js';
import {
    createTtsMediaBridge,
    TTS_MEDIA_CONTROL_GLOBAL,
} from '../src/tauri/main/adapters/android/android-tts-media-bridge.js';
import { createGenerationLifecycleService } from '../src/tauri/main/services/ai/generation-lifecycle-service.js';
import { createGenerationStatusBridge } from '../src/tauri/main/services/ai/generation-status-bridge.js';

test('Android native completion is independent from live progress updates', () => {
    const calls = [];
    const bridge = {
        has(methodName) {
            return ['supportsLiveUpdates', 'supportsNativeCompletion'].includes(methodName);
        },
        get(methodName) {
            if (methodName === 'supportsLiveUpdates') {
                return false;
            }
            if (methodName === 'supportsNativeCompletion') {
                return true;
            }
            throw new Error(`Unexpected get: ${methodName}`);
        },
        call(methodName, ...args) {
            calls.push([methodName, ...args]);
            return true;
        },
    };

    const statusBridge = createGenerationStatusBridge({ bridge });

    assert.equal(statusBridge.supportsProgressUpdates(), false);
    assert.equal(statusBridge.handlesCompletion(), true);
    assert.deepEqual(calls, []);
});
test('completion notifications never delay generation completion', async () => {
    let markNotificationStarted;
    let releaseNotification;
    const notificationStarted = new Promise((resolve) => {
        markNotificationStarted = resolve;
    });
    const notificationBlocked = new Promise((resolve) => {
        releaseNotification = resolve;
    });
    const service = createGenerationLifecycleService({
        notificationService: {
            prepareForGeneration: async () => true,
            notifyIfAllowed: async () => {
                markNotificationStarted();
                await notificationBlocked;
            },
        },
        statusBridge: {
            supportsProgressUpdates: () => false,
            reportProgress: () => false,
            handlesCompletion: () => false,
        },
        shouldNotifyCompletion: () => true,
        getNotificationTexts: () => ({
            successTitle: 'done',
            successBody: 'done',
            failureTitle: 'failed',
            failureBody: 'failed',
        }),
        normalizeFailureNotificationBody: (message) => message,
        estimateTokenCount: () => 0,
        progressThrottleMs: 1,
        progressMinCharsDelta: 1,
    });
    const lifecycle = service.createLifecycle({ quiet: false, chunkText: () => '' });
    lifecycle.begin();

    const completion = lifecycle.finish({ success: true });
    let completed = false;
    Promise.resolve(completion).then(() => { completed = true; });

    try {
        await notificationStarted;
        await Promise.resolve();
        assert.equal(completed, true);
    } finally {
        releaseNotification();
    }
});

test('non-quiet generation lifecycle forwards character and model metadata while quiet requests skip it', () => {
    const calls = [];
    const statusBridge = createGenerationStatusBridge({
        bridge: {
            has: (methodName) => methodName === 'setGenerationMetadata',
            get: () => false,
            call: (methodName, ...args) => {
                calls.push([methodName, ...args]);
                return true;
            },
        },
    });
    const service = createGenerationLifecycleService({
        notificationService: {
            prepareForGeneration: async () => true,
            notifyIfAllowed: async () => {},
        },
        statusBridge,
        shouldNotifyCompletion: () => false,
        getNotificationTexts: () => ({
            successTitle: 'done',
            successBody: 'done',
            failureTitle: 'failed',
            failureBody: 'failed',
        }),
        normalizeFailureNotificationBody: (message) => message,
        estimateTokenCount: () => 0,
        progressThrottleMs: 1,
        progressMinCharsDelta: 1,
    });

    const standard = service.createLifecycle({
        quiet: false,
        chunkText: () => '',
        metadata: { title: '  Alice  ', model: ' claude-sonnet-4-5 ' },
    });
    standard.begin();
    standard.finish({ success: true });

    const quiet = service.createLifecycle({
        quiet: true,
        chunkText: () => '',
        metadata: { title: 'Summary', model: 'gpt-4o-mini' },
    });
    quiet.begin();
    quiet.finish({ success: true });

    assert.deepEqual(calls, [['setGenerationMetadata', 'Alice', 'claude-sonnet-4-5']]);
});

test('Android island bridge parses HyperOS status JSON safely and dispatches settings intents', () => {
    const opened = [];
    const host = {
        TauriTavernAndroidAiBridge: {
            getIslandStatusJson: () => JSON.stringify({
                isAndroid: true,
                sdkInt: 36,
                isXiaomi: true,
                isHyperOsIsland: true,
                osVersionName: 'OS4.0',
                focusProtocol: 3,
                supportsLiveUpdates: true,
                canPostPromotedNotifications: false,
                notificationsEnabled: true,
            }),
            openPromotedNotificationSettings: () => { opened.push('promoted'); return true; },
            openXiaomiAutoStartSettings: () => { opened.push('autostart'); return true; },
            openXiaomiBatterySettings: () => { opened.push('battery'); return true; },
        },
    };

    const island = createAndroidIslandBridge({ host });
    assert.equal(island.isAvailable(), true);
    assert.deepEqual(island.getStatus(), {
        isAndroid: true,
        sdkInt: 36,
        isXiaomi: true,
        isHyperOsIsland: true,
        osVersionName: 'OS4.0',
        focusProtocol: 3,
        supportsLiveUpdates: true,
        canPostPromotedNotifications: false,
        notificationsEnabled: true,
    });
    assert.equal(island.openPromotedNotificationSettings(), true);
    assert.equal(island.openXiaomiAutoStartSettings(), true);
    assert.equal(island.openXiaomiBatterySettings(), true);
    assert.deepEqual(opened, ['promoted', 'autostart', 'battery']);

    assert.equal(createAndroidIslandBridge({ host: {} }).getStatus(), null);
    assert.equal(
        createAndroidIslandBridge({
            host: { TauriTavernAndroidAiBridge: { getIslandStatusJson: () => '{bad json' } },
        }).getStatus(),
        null,
    );

    const genericOpened = [];
    const genericIsland = createAndroidIslandBridge({
        host: {
            TauriTavernAndroidAiBridge: {
                getIslandStatusJson: () => JSON.stringify({
                    isAndroid: true,
                    sdkInt: 36,
                    isXiaomi: false,
                    isHyperOsIsland: false,
                    osVersionName: '',
                    focusProtocol: 0,
                    supportsLiveUpdates: true,
                    canPostPromotedNotifications: true,
                    notificationsEnabled: true,
                }),
                openPromotedNotificationSettings: () => { genericOpened.push('promoted'); return true; },
                openXiaomiBatterySettings: () => { genericOpened.push('battery'); return true; },
            },
        },
    });
    assert.deepEqual(genericIsland.getStatus(), {
        isAndroid: true,
        sdkInt: 36,
        isXiaomi: false,
        isHyperOsIsland: false,
        osVersionName: '',
        focusProtocol: 0,
        supportsLiveUpdates: true,
        canPostPromotedNotifications: true,
        notificationsEnabled: true,
    });
    assert.equal(genericIsland.openPromotedNotificationSettings(), true);
    assert.equal(genericIsland.openXiaomiBatterySettings(), true);
    assert.deepEqual(genericOpened, ['promoted', 'battery']);
});

test('TTS media bridge syncs Web MediaSession + Android native bridge and handles remote controls', () => {
    const nativeCalls = [];
    const controlEvents = [];
    const webActionHandlers = new Map();
    let positionState = null;

    class FakeMediaMetadata {
        constructor(init) {
            Object.assign(this, init);
        }
    }

    const fakeMediaSession = {
        metadata: null,
        playbackState: 'none',
        setActionHandler(action, handler) {
            webActionHandlers.set(action, handler);
        },
        setPositionState(state) {
            positionState = state;
        },
    };

    const host = {
        MediaMetadata: FakeMediaMetadata,
        TauriTavernAndroidTtsBridge: {
            updatePlayback(...args) {
                nativeCalls.push(['updatePlayback', ...args]);
            },
            stopPlayback() {
                nativeCalls.push(['stopPlayback']);
            },
        },
    };

    const bridge = createTtsMediaBridge({ host, mediaSession: fakeMediaSession });
    bridge.setControlHandlers({
        onPlay: () => controlEvents.push('play'),
        onPause: () => controlEvents.push('pause'),
        onStop: () => controlEvents.push('stop'),
    });

    assert.equal(
        bridge.updatePlayback({
            state: 'playing',
            title: 'Alice · Hello',
            artist: 'OpenAI TTS',
            positionMs: 1200,
            durationMs: 4500,
            canPause: true,
        }),
        true,
    );
    assert.equal(fakeMediaSession.playbackState, 'playing');
    assert.equal(fakeMediaSession.metadata.title, 'Alice · Hello');
    assert.deepEqual(positionState, { duration: 4.5, position: 1.2, playbackRate: 1 });

    assert.equal(host[TTS_MEDIA_CONTROL_GLOBAL]('pause'), true);
    assert.equal(host[TTS_MEDIA_CONTROL_GLOBAL]('play'), true);
    webActionHandlers.get('stop')();
    assert.deepEqual(controlEvents, ['pause', 'play', 'stop']);

    assert.equal(bridge.stopPlayback(), true);
    assert.equal(fakeMediaSession.playbackState, 'none');
    assert.equal(fakeMediaSession.metadata, null);
    assert.deepEqual(nativeCalls, [
        ['updatePlayback', 'playing', 'Alice · Hello', 'OpenAI TTS', 1200, 4500, true],
        ['stopPlayback'],
    ]);

    bridge.dispose();
    assert.equal(TTS_MEDIA_CONTROL_GLOBAL in host, false);
});
