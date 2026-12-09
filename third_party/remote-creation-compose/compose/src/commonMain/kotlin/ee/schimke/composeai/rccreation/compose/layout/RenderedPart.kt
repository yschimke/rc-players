package ee.schimke.composeai.rccreation.compose.layout

import ee.schimke.composeai.rccreation.common.RcRenderJournal

/**
 * KMP (rc-players): what one node's last render wrote, kept to be written again by copying it when
 * neither the node nor anything below it changed, and nothing it read of the render's shared state
 * reads differently: its record ([recorded]), the bytes it wrote to the body and to the global
 * section, and the states its render read, with the node of its subtree that read each one
 * ([reads], in pairs), which a copy reads again for the next render's sake. See
 * `RemoteDocumentSession.reuseUnchangedComponents`.
 */
internal class RenderedPart(
    val recorded: RcRenderJournal.Recorded,
    val body: ByteArray,
    val global: ByteArray,
    val reads: Array<Any?>,
) {
    /** Renders a node, or writes its [RenderedPart] in its place. */
    fun interface Renderer {
        fun render(node: RemoteComposeNode, render: () -> Unit)
    }
}
