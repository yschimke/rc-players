package ee.schimke.composeai.rcplayer.runtime

import ee.schimke.composeai.rcplayer.protocol.RcDocument

/**
 * What an extension has a player play in place of a document that has its operations: another
 * document, which may depend on things of the host's and change with them.
 *
 * A player makes one for the documents it plays in one place, and asks it again whenever the
 * document or anything the last answer read has changed.
 */
public fun interface RcDocumentRewriter {
  /**
   * What to play for [document] now, or null to play it as it is.
   *
   * [moved] says what each id of the document this was last asked about is in this one, which
   * continues it; it is null for the first document, and for one that starts afresh. When nothing
   * but the host's things changed, [document] is the same instance as before.
   */
  public fun rewrite(document: RcDocument, moved: ((Int) -> Int)?): RcRewrittenDocument?
}

/**
 * What an [RcDocumentRewriter] made of a document.
 *
 * [moved] is how the one it made before continues in [document]: what each of that one's ids is
 * now, those that stayed included, or empty when they all did. A player keeps the state of what an
 * id names, so an id must not be given to something else in the version that drops its meaning. It
 * is null when [document] continues nothing, and is played from its start.
 */
public class RcRewrittenDocument(
  public val document: RcDocument,
  public val moved: Map<Int, Int>? = null,
)
