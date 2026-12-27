package ee.schimke.composeai.rccreation.compose.capture

import ee.schimke.composeai.rccreation.common.RemoteComposeWriter
import ee.schimke.composeai.rccreation.common.RemoteWriter
import ee.schimke.composeai.rccreation.compose.layout.RemoteExtensionScope
import ee.schimke.composeai.rccreation.compose.state.RemoteStateClock
import ee.schimke.composeai.rccreation.compose.state.RemoteStatePlacement
import ee.schimke.composeai.rcplayer.protocol.RcExtensionOperation

/** Opens a vendor's container, whose operation is built as it is written. */
internal data class StartExtensionWriterOp(
    val operation: RemoteExtensionScope.() -> RcExtensionOperation,
    val states: ContainerStates,
) : WriterOp {
    override fun write(writer: RemoteComposeWriter, creationState: RemoteComposeCaptureState) {
        val scope = RemoteExtensionScope(creationState)
        writer.startExtension(scope.operation(), scope.reads)
        val placement =
            creationState.statePlacement as ContainerStatePlacement?
                ?: ContainerStatePlacement(writer).also { creationState.statePlacement = it }
        placement.open += states to writer.openExtensions
    }
}

internal data object EndExtensionWriterOp : WriterOp {
    override fun write(writer: RemoteComposeWriter, creationState: RemoteComposeCaptureState) {
        val placement = creationState.statePlacement as ContainerStatePlacement
        placement.open.removeAt(placement.open.lastIndex)
        if (placement.open.isEmpty()) creationState.statePlacement = null
        writer.endExtension()
    }
}

/**
 * When the content of a container was composed, or drawn: a mutable state made meanwhile is the
 * container's own, one for each copy of the content.
 */
internal class ContainerStates {
    /** The runs of the content that made something, but for the last. */
    private val runs = ArrayList<LongRange>()
    private var start = Long.MAX_VALUE
    private var end = Long.MAX_VALUE

    /** What was found to be the container's, however often its content runs again. */
    private val own = HashSet<Any>()

    /** The content starts to run. */
    fun start() {
        if (start != Long.MAX_VALUE && end > start + 1) runs += start..end
        start = RemoteStateClock.next()
        end = Long.MAX_VALUE
    }

    fun end() {
        end = RemoteStateClock.next()
    }

    /**
     * Whether [state] was made in the content. A part of the content that is composed again by
     * itself makes its states after the last [end]. So may something outside, but the content reads
     * that only once it has run again.
     */
    fun made(state: Any, madeAt: Long): Boolean =
        state in own || (madeAt > start || runs.any { madeAt in it }).also { if (it) own += state }
}

/** The containers whose bodies are being written, outermost first. */
private class ContainerStatePlacement(private val writer: RemoteWriter) : RemoteStatePlacement {
    /** Each one's states, and its number among the writer's open containers. */
    val open = ArrayList<Pair<ContainerStates, Int>>()

    override fun declare(state: Any, madeAt: Long, declare: () -> Int): Int {
        val container = open.lastOrNull { (states, _) -> states.made(state, madeAt) }
        var id = 0
        writer.declareInExtension(container?.second ?: 0) { id = declare() }
        return id
    }
}
