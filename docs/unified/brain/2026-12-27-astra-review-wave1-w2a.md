# xMusic review of Wave 1 and W2-A

Read-only review of `784457e..5ec6f8a` on main, 2026-12-27. W2-B implementation is outside scope.

## Verdict — REQUEST CHANGES

The watchdog can race the audio callback, and WASAPI latency polling races the backend during a default-device change. Resolve these before integrating live device controls. Findings below use line numbers at `5ec6f8a`. Kotlin basenames refer to the changed source or test in the named package. Native paths are relative to `native/xcore/`.

## BLOCKER

**B1 · The final watchdog attempt violates callback ownership.** `src/engine.cpp:1168–1204,517–539,751–757,1007–1008`, `src/engine.h:187–189,239`. A successful third start can leave a live device with no completed callbacks for four seconds. The cap path writes plain `cb_.state` and `fade`, publishes and pushes into the callback's SPSC event queue from the decoder thread. A stalled callback can resume during any of those operations. This is a C++ data race and permits two publishers and two event producers. The engine can also stay marked running on a frozen device after giving up. Quiesce the device and drain commands under the normal stop protocol, recheck progress and playback intent, then publish the terminal pause and one error with exclusive ownership. Test a blocked callback released exactly at the cap and an explicit retry.

**B2 · Latency polling races WASAPI rerouting.** `src/engine.cpp:212–242,1083–1104`, `third_party/miniaudio/miniaudio.h:22614–22645,24227–24230,24284–24291,24499–24508,24602–24609`. Default playback enables automatic routing. Miniaudio clears and replaces the plain client pointer and rewrites period fields on a notification path outside `Engine::mu_`. The getter reads those fields and invokes the borrowed interface on the polling thread. The engine try-lock only excludes engine operations. Query on a COM-initialized owner with lifetime synchronized to backend changes, or own rerouting through serialized reopen and sample at open. Publish a cached duration atomically, invalidate it on stop/reroute and add live EQ delay on read. Stress default-output changes during polling. The positive latency branch also omits the extra period specified in W1-A §3.2 line 260. Reconcile this with a measured latency test.

## HIGH

### W1-A · Audio continuity and recovery

**H1 · Reset can replay old audio or drop the start of the new position.** `src/engine.cpp:430,482,679–697,729–741,751–757`. The callback discards output before the mixer consumes seek/set-track commands. The worker can publish an old FFT result after that discard and only then notice the generation change. Conversely, its input discard can include samples already rendered after the seek. Tag blocks with the generation established when commands are applied, reset history at that boundary, and reject obsolete output on consumption. Test by blocking a convolution across a seek and checking the first new impulse and absence of stale samples beyond the intended mixer fade.

**H2 · Live EQ toggles bypass the intended crossfade.** `src/engine.cpp:617–622,651–653,690–705,718–747`, `src/eq_fir.cpp:248–255`. Enabling immediately stops direct output before a 2,048-frame block or dry delay is ready, so callbacks get zeros. Disabling publishes bypass as soon as the worker produces the last fade block, skipping that block and any unread output when the callback switches to the undelayed mixer. Prime with continuous dry history and let the callback complete a latency-aware handoff after consuming the ramp. Test actual `Engine::render` with 480-frame callbacks and a continuous tone in both directions. The no-click test at `tests/xcore_tests.cpp:860–894` only switches between active filters.

**H3 · Failed device changes strand playback.** `src/engine.cpp:586–600,1168–1172`, `XCoreEqDeviceTest.kt:53–61`. Selection commits before reopening. If init/start fails, output is stopped, published state can remain PLAYING, the normal watchdog has no running device or prior retries, and selecting the same ID returns success without reopening. Keep the last working selection, roll back and restart it on failure, or publish PAUSED and one device error if recovery fails. Distinguish the requested ID from the effective fallback so reconnecting a missing device is retryable. Inject open and start failures during active playback. The JNI test changes IDs on an unopened engine.
