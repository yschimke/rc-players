package ee.schimke.composeai.rcplayer.compose

/**
 * Returns once Skia can be called. On Wasm Skiko's module loads asynchronously, and a test that
 * makes a Skia object (a `Path`) before it has loaded fails with `... is not a function`; whether
 * it has loaded by then depends on which tests ran first. Elsewhere Skia is ready at once.
 */
internal expect suspend fun awaitSkia()
