/*
 * Copyright 2026 The Android Open Source Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package ee.schimke.composeai.rccreation.compose.modifier

import androidx.compose.runtime.ProvidableCompositionLocal
import androidx.compose.runtime.staticCompositionLocalOf

// LOCAL PATCH (rc-players): an explicit component id for the component this modifier decorates.
// Upstream allocates every component id from a counter, so ids are positional: an insertion
// renumbers every later component, and nothing outside the document can name one. A host that
// keys anything on a component (an editor's per-node bounds, carried player state) gives it a
// stable id of its own. It writes no operation; `RemoteComposeNode.resolveModifier` reads it.
internal class ComponentIdModifier(val id: Int) : RemoteModifier.Element

/**
 * The highest component id [componentId] accepts. A document allocates its own ids in two ranges
 * that count down: the writer's from `-2` (the root, content sections), and composition's from
 * `-1_000_000`. Explicit ids live below both, from here down, so they can never meet an allocated
 * one.
 */
public const val MaxExplicitComponentId: Int = -2_000_000

/**
 * Gives the component this modifier decorates the component id [id], instead of the next one the
 * document allocates.
 *
 * [id] must be at most [MaxExplicitComponentId]. An id is honoured once per document; a second
 * component asking for the same one gets an allocated id instead, so a modifier a component library
 * applies to two of its nodes can never give the document a duplicate.
 */
public fun RemoteModifier.componentId(id: Int): RemoteModifier {
    require(id <= MaxExplicitComponentId) {
        "Explicit component ids are at most $MaxExplicitComponentId, below the document's own; was $id"
    }
    return then(ComponentIdModifier(id))
}

internal val RemoteModifier.requestedComponentId: Int?
    get() =
        foldIn<Int?>(null) { requested, element ->
            requested ?: (element as? ComponentIdModifier)?.id
        }

// LOCAL PATCH (rc-players): component ids from composition keys, for documents that change by edits
// (rc-players' docs/design/RC_STREAM.md). Positional ids renumber every later component when one is
// inserted or removed, so a player cannot tell which component is which across versions and an edit
// list rewrites every later component. With this on, a component's id comes from where it is in the
// composition (`currentCompositeKeyHashCode`), so a list keyed by item (`key(item.id)`) gives each
// item the same id in every version.

/**
 * Whether components composed under it take their ids from their composition keys rather than from
 * the document's counter. Off by default: the ids, and so the bytes, are then exactly what
 * AndroidX's creation writes.
 *
 * Siblings with the same composition key (a loop without `key`) share a hash; they take the next
 * free ids in render order, as positional ids would. An explicit [componentId] still wins.
 */
public val LocalKeyedComponentIds: ProvidableCompositionLocal<Boolean> = staticCompositionLocalOf {
    false
}

/** The first keyed id: keyed ids count down from here in pairs (a component, its content). */
internal const val KeyedComponentIdTop: Int = -1_500_000

/** How many keyed pairs fit between [KeyedComponentIdTop] and [MaxExplicitComponentId]. */
internal const val KeyedComponentIdSlots: Int = (KeyedComponentIdTop - MaxExplicitComponentId) / 2

/** How far a collision probes before the component falls back to an allocated id. */
internal const val KeyedComponentIdProbes: Int = 1024

/**
 * The keyed id pair for [key] that [claim] accepts first, probing from the key's own slot: the
 * component's id, and the one below it for its content section. Null if every probe is taken.
 */
internal inline fun keyedComponentId(key: Long, claim: (Int) -> Boolean): Int? {
    val mixed = key xor (key ushr 29) xor (key ushr 47)
    val home = ((mixed % KeyedComponentIdSlots) + KeyedComponentIdSlots) % KeyedComponentIdSlots
    for (probe in 0 until KeyedComponentIdProbes) {
        val slot = ((home + probe) % KeyedComponentIdSlots).toInt()
        val id = KeyedComponentIdTop - 2 * slot
        if (claim(id)) {
            claim(id - 1)
            return id
        }
    }
    return null
}

/**
 * LOCAL PATCH (rc-players): the data ids allocated from here on are keyed by [key] (a component's
 * composition key, 0 for none): see `RemoteWriter.dataIdScope`. Only with `LocalKeyedComponentIds`,
 * whose keys are the only non-zero ones.
 */
internal fun ee.schimke.composeai.rccreation.compose.capture.RemoteComposeCreationState.dataIdScope(
    key: Long,
) {
    dataIdScopeKey = key
    (document as? ee.schimke.composeai.rccreation.compose.capture.RemoteComposeWriterAdapter)
        ?.delegate
        ?.dataIdScope(key)
}
