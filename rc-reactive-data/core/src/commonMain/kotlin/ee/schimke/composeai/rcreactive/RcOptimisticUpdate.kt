package ee.schimke.composeai.rcreactive

import ee.schimke.composeai.rcdata.RcDataType
import ee.schimke.composeai.rcplayer.protocol.RcExtendedOpcode
import ee.schimke.composeai.rcplayer.protocol.RcExtensionOperation
import ee.schimke.composeai.rcplayer.protocol.RcOperationCodec
import ee.schimke.composeai.rcplayer.protocol.RcOperationSpec
import ee.schimke.composeai.rcplayer.protocol.RcWireReader
import ee.schimke.composeai.rcplayer.protocol.RcWireWriter

/**
 * An action, for a click or any other handler: calls the host's action [name] with the part
 * [refId], as `RcDataHostAction` does, and shows [changes] to the same source from that moment
 * until its outcome is here. When the host refuses the action, or fails, all of them are undone.
 *
 * `reactive-data.json` beside this module's build file is its schema for AndroidX's generator.
 */
public data class RcOptimisticUpdate(
  val name: String,
  val refId: Int,
  val changes: List<Change>,
) : RcExtensionOperation {
  /**
   * The part [refId] is to show the value [valueId] has, of the type [type], when it runs. With no
   * type [valueId] is another part, and [refId] shows all that is in it: an object or a list.
   */
  public data class Change(val refId: Int, val type: RcDataType?, val valueId: Int) {
    init {
      require(type != RcDataType.Count && type != RcDataType.Presence) { "$type cannot be written" }
    }
  }

  override val extensionId: String
    get() = RcReactiveData.id

  override val codec: RcOperationCodec<RcOptimisticUpdate>
    get() = OptimisticUpdateCodec

  override val opcode: Int
    get() = codec.spec.opcode
}

internal object OptimisticUpdateCodec : RcOperationCodec<RcOptimisticUpdate> {
  override val spec =
    RcOperationSpec(RcExtendedOpcode.of(RcReactiveData.VENDOR_ID, 16), "OptimisticUpdate")

  override fun decode(input: RcWireReader) =
    RcOptimisticUpdate(
      input.readUtf8("actionName", MAX_NAME_BYTES),
      input.readId("refId"),
      List(input.readU16("changes")) {
        RcOptimisticUpdate.Change(
          input.readId("refId"),
          input.readU8("valueType").let { wire ->
            if (wire == PART) null
            else
              WRITTEN.firstOrNull { it.wire == wire }
                ?: input.fail("valueType", "No type $wire that can be written")
          },
          input.readId("valueId"),
        )
      },
    )

  override fun encode(output: RcWireWriter, value: RcOptimisticUpdate) {
    output.writeUtf8(value.name)
    output.writeInt(value.refId)
    output.writeU16(value.changes.size)
    for (change in value.changes) {
      output.writeInt(change.refId)
      output.writeU8(change.type?.wire ?: PART)
      output.writeInt(change.valueId)
    }
  }
}

private const val MAX_NAME_BYTES = 4_000

/** What is written in the place of a type when a change is a whole part. */
private const val PART = 255

private val WRITTEN =
  listOf(RcDataType.Text, RcDataType.Integer, RcDataType.Float, RcDataType.Boolean)
