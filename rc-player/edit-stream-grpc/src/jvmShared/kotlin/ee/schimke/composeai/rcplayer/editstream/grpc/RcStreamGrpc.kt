package ee.schimke.composeai.rcplayer.editstream.grpc

import ee.schimke.composeai.rcplayer.editstream.RcStreamMessage
import ee.schimke.composeai.rcplayer.editstream.RcStreamReceiver
import io.grpc.BindableService
import io.grpc.CallOptions
import io.grpc.Channel
import io.grpc.Context
import io.grpc.Contexts
import io.grpc.Metadata
import io.grpc.MethodDescriptor
import io.grpc.ServerCall
import io.grpc.ServerCallHandler
import io.grpc.ServerInterceptor
import io.grpc.ServerInterceptors
import io.grpc.ServerServiceDefinition
import io.grpc.ServiceDescriptor
import io.grpc.Status
import io.grpc.StatusException
import io.grpc.kotlin.ClientCalls
import io.grpc.kotlin.ServerCalls
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import kotlin.coroutines.EmptyCoroutineContext
import kotlinx.coroutines.channels.Channel as MessageChannel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.flow.receiveAsFlow

/**
 * The RC stream session (docs/design/RC_STREAM.md) as a gRPC service, `rc.stream.v1.RcStream`
 * (`rc_stream.proto`): one bidirectional `Follow` call per player, each message one protocol frame,
 * the document named by the [DOCUMENT] header.
 *
 * Nothing here depends on the transport: the same service is served over HTTP/2, in-process, or on
 * Android over the binder between apps (`RcStreamBinderServer`, `rcStreamBinderChannel`).
 *
 * - A call completes with OK after `End`. One that fails with UNAVAILABLE is a drop: the player
 *   reconnects and resumes with the version it holds ([playRcStream] does).
 * - NOT_FOUND: the server has no such document. INVALID_ARGUMENT: no [DOCUMENT] header, or a frame
 *   that does not decode.
 */
public object RcStreamGrpc {
  public const val SERVICE: String = "rc.stream.v1.RcStream"

  /** The request header naming the document to follow, as a WebSocket's path does. */
  public val DOCUMENT: Metadata.Key<String> =
    Metadata.Key.of("rc-document", Metadata.ASCII_STRING_MARSHALLER)

  /** `Follow`: each message is a `Frame`, whose only field is one protocol message's bytes. */
  public val FOLLOW: MethodDescriptor<ByteArray, ByteArray> =
    MethodDescriptor.newBuilder(FrameMarshaller, FrameMarshaller)
      .setType(MethodDescriptor.MethodType.BIDI_STREAMING)
      .setFullMethodName(MethodDescriptor.generateFullMethodName(SERVICE, "Follow"))
      .build()

  public val SERVICE_DESCRIPTOR: ServiceDescriptor = ServiceDescriptor(SERVICE, FOLLOW)

  internal val DOCUMENT_CONTEXT: Context.Key<String> = Context.key("rc-document")
}

/**
 * The `RcStream` service over [follow]: given the document a player names and what the player says,
 * the messages to send it, or null when there is no such document. An `RcDocumentHost`'s `connect`
 * is one, looked up by name:
 * ```
 * RcStreamGrpcService { name, upstream -> hosts[name]?.connect(upstream) }
 * ```
 *
 * When [follow]'s messages end with `End` the call completes with OK; when they complete without
 * one (the creator went away) it fails with UNAVAILABLE, so the player reconnects.
 */
public class RcStreamGrpcService(
  private val follow:
    (document: String, upstream: Flow<RcStreamMessage.Upstream>) -> Flow<
        RcStreamMessage.Downstream,
      >?,
) : BindableService {
  override fun bindService(): ServerServiceDefinition =
    ServerInterceptors.intercept(
      ServerServiceDefinition.builder(RcStreamGrpc.SERVICE_DESCRIPTOR)
        .addMethod(
          ServerCalls.bidiStreamingServerMethodDefinition(
            EmptyCoroutineContext,
            RcStreamGrpc.FOLLOW,
            ::serve,
          ),
        )
        .build(),
      DocumentHeader,
    )

  private fun serve(requests: Flow<ByteArray>): Flow<ByteArray> = flow {
    val document =
      RcStreamGrpc.DOCUMENT_CONTEXT.get()
        ?: throw StatusException(Status.INVALID_ARGUMENT.withDescription("No rc-document header"))
    val upstream = requests.mapNotNull { frame ->
      try {
        RcStreamMessage.decodeUpstream(frame)
      } catch (e: IllegalArgumentException) {
        throw StatusException(Status.INVALID_ARGUMENT.withDescription(e.message).withCause(e))
      }
    }
    val downstream =
      follow(document, upstream)
        ?: throw StatusException(Status.NOT_FOUND.withDescription("No document $document"))
    var ended = false
    downstream.collect { message ->
      if (message is RcStreamMessage.End) ended = true
      emit(message.encode())
    }
    if (!ended) {
      throw StatusException(Status.UNAVAILABLE.withDescription("The creator went away"))
    }
  }

  /** Puts the [RcStreamGrpc.DOCUMENT] header where the call's coroutine reads it. */
  private object DocumentHeader : ServerInterceptor {
    override fun <ReqT, RespT> interceptCall(
      call: ServerCall<ReqT, RespT>,
      headers: Metadata,
      next: ServerCallHandler<ReqT, RespT>,
    ): ServerCall.Listener<ReqT> {
      val document = headers.get(RcStreamGrpc.DOCUMENT)
      val context = Context.current().withValue(RcStreamGrpc.DOCUMENT_CONTEXT, document)
      return Contexts.interceptCall(context, call, headers, next)
    }
  }
}

/**
 * One `Follow` call: what the creator of [document] sends, given [upstream], what the player says.
 * Fails with a [StatusException] as the call does; see [RcStreamGrpc].
 */
public fun Channel.followRcStream(
  document: String,
  upstream: Flow<RcStreamMessage.Upstream>,
  callOptions: CallOptions = CallOptions.DEFAULT,
): Flow<RcStreamMessage.Downstream> {
  val headers = Metadata().apply { put(RcStreamGrpc.DOCUMENT, document) }
  return ClientCalls.bidiStreamingRpc(
      this,
      RcStreamGrpc.FOLLOW,
      upstream.map { it.encode() },
      callOptions,
      headers,
    )
    .mapNotNull { RcStreamMessage.decodeDownstream(it) }
}

/**
 * A player following [document]: each version [receiver] makes, as an update to show, until the
 * stream ends. Each is acknowledged once the collector has taken it. [display] is said after every
 * `Start`.
 *
 * A dropped call (UNAVAILABLE) is reconnected after [retryDelayMillis] for that attempt, and the
 * creator continues from the version [receiver] holds; null gives up, failing with the drop. Any
 * other status fails the flow.
 */
public fun Channel.playRcStream(
  document: String,
  receiver: RcStreamReceiver = RcStreamReceiver(),
  display: RcStreamMessage.Display? = null,
  callOptions: CallOptions = CallOptions.DEFAULT,
  retryDelayMillis: (attempt: Int) -> Long? = { attempt ->
    if (attempt < 8) 100L shl minOf(attempt, 5) else null
  },
): Flow<RcStreamReceiver.Update> = flow {
  var attempt = 0
  // Set while the collector has an update: what it throws is its own, never a drop.
  var emitting = false
  while (true) {
    val upstream = MessageChannel<RcStreamMessage.Upstream>(MessageChannel.UNLIMITED)
    val drop =
      try {
        followRcStream(document, upstream.receiveAsFlow(), callOptions).collect { message ->
          val update = receiver.receive(message)
          update.upstream.forEach { upstream.send(it) }
          if (message is RcStreamMessage.Start && display != null) upstream.send(display)
          if (update.version != null) {
            attempt = 0
            emitting = true
            emit(update)
            emitting = false
            receiver.ack(update)?.let { upstream.send(it) }
          }
        }
        if (receiver.endReason != null) return@flow
        StatusException(Status.UNAVAILABLE.withDescription("The call completed without End"))
      } catch (e: StatusException) {
        if (emitting || e.status.code != Status.Code.UNAVAILABLE) throw e
        e
      } finally {
        upstream.close()
      }
    delay(retryDelayMillis(attempt++) ?: throw drop)
  }
}

/** A `Frame` message: field 1, the protocol message's bytes. Unknown fields are skipped. */
internal object FrameMarshaller : MethodDescriptor.Marshaller<ByteArray> {
  override fun stream(value: ByteArray): InputStream {
    val out = ByteArrayOutputStream(value.size + 6)
    out.write(0x0A)
    var size = value.size
    while (size >= 0x80) {
      out.write((size and 0x7f) or 0x80)
      size = size ushr 7
    }
    out.write(size)
    out.write(value)
    return ByteArrayInputStream(out.toByteArray())
  }

  override fun parse(stream: InputStream): ByteArray {
    val bytes = stream.readAll()
    var at = 0
    fun varint(): Long {
      var value = 0L
      var shift = 0
      while (true) {
        require(at < bytes.size && shift < 64) { "A Frame is cut short" }
        val b = bytes[at++].toInt()
        value = value or ((b and 0x7f).toLong() shl shift)
        if (b and 0x80 == 0) return value
        shift += 7
      }
    }
    fun skip(count: Long) {
      require(count >= 0 && bytes.size - at >= count) { "A Frame is cut short" }
      at += count.toInt()
    }
    var frame = ByteArray(0)
    while (at < bytes.size) {
      val key = varint()
      when ((key and 7).toInt()) {
        0 -> varint()
        1 -> skip(8)
        2 -> {
          val size = varint()
          if (key ushr 3 == 1L) {
            require(size >= 0 && bytes.size - at >= size) { "A Frame is cut short" }
            frame = bytes.copyOfRange(at, at + size.toInt())
          }
          skip(size)
        }
        5 -> skip(4)
        else -> throw IllegalArgumentException("Not a Frame: wire type ${key and 7}")
      }
    }
    return frame
  }

  private fun InputStream.readAll(): ByteArray {
    val out = ByteArrayOutputStream()
    val buffer = ByteArray(8192)
    while (true) {
      val read = read(buffer)
      if (read < 0) return out.toByteArray()
      out.write(buffer, 0, read)
    }
  }
}
