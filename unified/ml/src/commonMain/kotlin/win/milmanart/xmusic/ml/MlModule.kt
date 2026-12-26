package win.milmanart.xmusic.ml

/**
 * Version marker of the extensible ML/accelerator contract surface in `:ml`.
 *
 * The module contains pure data/verification/policy contracts plus deterministic fakes; native
 * runtime adapters live in platform source sets (see `UnwiredWindowsDirectMlBridge`,
 * `AndroidFocusBridge`, `UnwiredAppleCoreMlBridge`) and future adapter modules.
 */
object MlModule {
    const val CONTRACT_VERSION: Int = 1
}
