package mill.javalib.maven.resolver.worker.impl

import mill.javalib.internal.MavenResolverSupport.Log
import org.slf4j.{ILoggerFactory, IMarkerFactory, Logger, Marker}
import org.slf4j.event.Level
import org.slf4j.helpers.{BasicMarkerFactory, LegacyAbstractLogger, MessageFormatter, NOPMDCAdapter}
import org.slf4j.spi.{MDCAdapter, SLF4JServiceProvider}

/**
 * The SLF4J binding of the worker's classloader: Maven Resolver's warnings and errors go to
 * the Mill logger of the latest resolution (Maven Resolver logs from its own threads, so
 * there is no better owner; with parallel resolutions a message can appear under another
 * module's task), its info messages to that logger's debug level. Without a binding, SLF4J
 * drops them. The messages about a request (POMs, downloads, checksums) do not come this
 * way: they go to that request's own logger through its listeners.
 */
object WorkerLogging {

  @volatile var current: Log = NoLog

  object NoLog extends Log {
    def debug(msg: String): Unit = ()
    def warn(msg: String): Unit = ()
    def ticker(msg: String): Unit = ()
  }

  private final class ForwardingLogger(loggerName: String) extends LegacyAbstractLogger {
    name = loggerName
    def isTraceEnabled: Boolean = false
    def isDebugEnabled: Boolean = false
    def isInfoEnabled: Boolean = true
    def isWarnEnabled: Boolean = true
    def isErrorEnabled: Boolean = true
    protected def getFullyQualifiedCallerName: String = null
    protected def handleNormalizedLoggingCall(
        level: Level,
        marker: Marker,
        messagePattern: String,
        arguments: Array[Object],
        throwable: Throwable
    ): Unit = {
      val message = MessageFormatter.basicArrayFormat(messagePattern, arguments) +
        Option(throwable).fold("")(t => s": $t")
      level match {
        case Level.ERROR | Level.WARN => current.warn(s"Maven Resolver: $message")
        case _ => current.debug(s"Maven Resolver: $message")
      }
    }
  }

  /** Registered in META-INF/services/org.slf4j.spi.SLF4JServiceProvider. */
  final class Provider extends SLF4JServiceProvider {
    private val loggerFactory: ILoggerFactory = (name: String) => ForwardingLogger(name): Logger
    private val markerFactory = BasicMarkerFactory()
    private val mdcAdapter = NOPMDCAdapter()
    def getLoggerFactory: ILoggerFactory = loggerFactory
    def getMarkerFactory: IMarkerFactory = markerFactory
    def getMDCAdapter: MDCAdapter = mdcAdapter
    def getRequestedApiVersion: String = "2.0.99"
    def initialize(): Unit = ()
  }
}
