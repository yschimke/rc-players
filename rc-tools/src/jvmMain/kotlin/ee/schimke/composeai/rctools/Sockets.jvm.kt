package ee.schimke.composeai.rctools

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import org.slf4j.Logger
import org.slf4j.helpers.NOPLogger

internal actual val blocking: CoroutineDispatcher = Dispatchers.IO

internal actual val quiet: Logger = NOPLogger.NOP_LOGGER

internal actual fun letSignalsStop() {}

internal actual fun removeSocket(path: String) {
  val file = Path.of(path)
  if (Files.exists(file) && Files.readAttributes(file, BasicFileAttributes::class.java).isOther) {
    Files.delete(file)
  }
}
