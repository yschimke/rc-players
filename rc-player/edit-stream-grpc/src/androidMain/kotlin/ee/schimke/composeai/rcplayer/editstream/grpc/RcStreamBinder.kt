package ee.schimke.composeai.rcplayer.editstream.grpc

import android.app.Service
import android.content.ComponentName
import android.content.Context
import android.os.IBinder
import io.grpc.BindableService
import io.grpc.ManagedChannel
import io.grpc.Server
import io.grpc.binder.AndroidComponentAddress
import io.grpc.binder.BinderChannelBuilder
import io.grpc.binder.BinderServerBuilder
import io.grpc.binder.IBinderReceiver
import io.grpc.binder.SecurityPolicies
import io.grpc.binder.SecurityPolicy
import io.grpc.binder.ServerSecurityPolicy

/**
 * [grpcService] (an [RcStreamGrpcService]) served over the binder from [service], an Android
 * `Service`: return [onBind] from its `onBind`, and call [shutdown] from its `onDestroy`. Players in
 * other apps connect with [rcStreamBinderChannel]. [policy] decides which apps may: by default only
 * this one (the same UID), so name the callers you allow, for example by signature.
 */
public class RcStreamBinderServer(
  service: Service,
  grpcService: BindableService,
  policy: ServerSecurityPolicy = ServerSecurityPolicy.newBuilder().build(),
) {
  private val binder = IBinderReceiver()
  private val server: Server =
    BinderServerBuilder.forAddress(AndroidComponentAddress.forContext(service), binder)
      .securityPolicy(policy)
      .addService(grpcService)
      .build()
      .start()

  /** What the `Service`'s `onBind` returns. */
  public fun onBind(): IBinder? = binder.get()

  /** Ends every call, for the `Service`'s `onDestroy`. */
  public fun shutdown() {
    server.shutdownNow()
  }
}

/**
 * A channel to the [RcStreamBinderServer] in [component], another app's `Service` or this one's, for
 * [followRcStream] and [playRcStream]. [policy] decides which server apps are trusted: by default
 * only this one; name the creator's app, for example by its signature
 * (`SecurityPolicies.hasSignature`). Shut it down when done.
 */
public fun Context.rcStreamBinderChannel(
  component: ComponentName,
  policy: SecurityPolicy = SecurityPolicies.internalOnly(),
): ManagedChannel =
  BinderChannelBuilder.forAddress(AndroidComponentAddress.forComponent(component), this)
    .securityPolicy(policy)
    .build()
