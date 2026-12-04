package mill.javalib.maven.resolver.worker.impl

import mill.javalib.internal.MavenResolverSupport
import mill.javalib.internal.MavenResolverSupport.{
  Log,
  Module,
  Repository,
  Request,
  ResolvedArtifact,
  SessionConfig,
  TreeNode
}
import mill.javalib.maven.resolver.core.MavenResolverEngine
import org.eclipse.aether.{
  AbstractRepositoryListener,
  ConfigurationProperties,
  DefaultRepositoryCache,
  DefaultRepositorySystemSession,
  DefaultSessionData,
  RepositoryCache,
  RepositoryEvent,
  RepositorySystemSession,
  SessionData
}
import org.eclipse.aether.artifact.{
  Artifact,
  ArtifactProperties,
  DefaultArtifact,
  DefaultArtifactType
}
import org.eclipse.aether.collection.CollectRequest
import org.eclipse.aether.graph.{Dependency, DependencyFilter, DependencyNode, Exclusion}
import org.eclipse.aether.repository.RemoteRepository
import org.eclipse.aether.resolution.{
  ArtifactDescriptorRequest,
  ArtifactRequest,
  ArtifactResolutionException
}
import org.eclipse.aether.transfer.{
  AbstractTransferListener,
  ArtifactNotFoundException,
  TransferEvent
}
import org.eclipse.aether.util.artifact.JavaScopes
import org.eclipse.aether.util.filter.DependencyFilterUtils
import org.eclipse.aether.util.graph.manager.DependencyManagerUtils
import org.eclipse.aether.util.repository.AuthenticationBuilder

import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import scala.collection.mutable
import scala.jdk.CollectionConverters.*

//noinspection ScalaUnusedSymbol - invoked dynamically as a worker.
/**
 * One Maven Resolver `RepositorySystem` and session for the whole build; thread-safe, so
 * modules can resolve concurrently.
 */
class MavenResolverWorkerImpl(config: SessionConfig) extends MavenResolverSupport.Api {

  private val engine: MavenResolverEngine = MavenResolverEngine(
    config.localRepositoryPath,
    config.userSettingsPath,
    config.globalSettingsPath,
    config.offline,
    config.environment
  )

  override def resolve(request: Request, log: Log): Seq[ResolvedArtifact] = {
    val caches = Caches.acquire()
    WorkerLogging.current = log
    try resolve0(request, log, caches)
    finally Caches.release()
  }

  override def tree(request: Request, log: Log): Seq[TreeNode] = {
    val caches = Caches.acquire()
    WorkerLogging.current = log
    try {
      val resolution = Resolution(request, log, caches)
      // records the versions before dependency management, for the tree
      resolution.session.setConfigProperty(DependencyManagerUtils.CONFIG_PROP_VERBOSE, true)
      val root = engine.system
        .collectDependencies(resolution.session, resolution.collectRequest)
        .getRoot
      def convert(node: DependencyNode): TreeNode = {
        val a = node.getArtifact
        TreeNode(
          groupId = a.getGroupId,
          artifactId = a.getArtifactId,
          version = a.getVersion,
          classifier = a.getClassifier,
          scope = node.getDependency.getScope,
          premanagedVersion =
            Option(DependencyManagerUtils.getPremanagedVersion(node)).getOrElse(""),
          module = resolution.isModule(a),
          children = node.getChildren.asScala.toSeq.map(convert)
        )
      }
      root.getChildren.asScala.toSeq.map(convert)
    } catch {
      case e: Exception =>
        throw RuntimeException(MavenResolverWorkerImpl.describe(e), e)
    } finally Caches.release()
  }

  private def resolve0(
      request: Request,
      log: Log,
      caches: (RepositoryCache, SessionData)
  ): Seq[ResolvedArtifact] =
    try {
      val resolution = Resolution(request, log, caches)
      // Maven's classpath scopes: `compile` = compile + provided + system, `runtime` =
      // compile + runtime. Transitive dependencies get their derived scope, so a runtime
      // dependency of a compile dependency is on the runtime classpath only (`mvn` too).
      val classpathFilter = request.classpath match {
        case "compile" => DependencyFilterUtils.classpathFilter(JavaScopes.COMPILE)
        case "runtime" => DependencyFilterUtils.classpathFilter(JavaScopes.RUNTIME)
        case other => throw IllegalArgumentException(s"Unknown classpath type: $other")
      }
      // Mill's modules are nodes of the graph (for their dependencies) but have no
      // artifact to resolve: their classes are on the classpath through Mill
      val notAModule: DependencyFilter = (node, _) =>
        node.getArtifact == null || !resolution.isModule(node.getArtifact)
      val result = engine.resolve(
        resolution.session,
        resolution.collectRequest,
        DependencyFilterUtils.andFilter(classpathFilter, notAModule)
      )
      val artifacts = result.getArtifactResults.asScala.filter(_.isResolved).toSeq
        .map(_.getArtifact)
        .filter { a =>
          val tpe = a.getProperty(ArtifactProperties.TYPE, a.getExtension)
          request.artifactTypes.isEmpty || request.artifactTypes.contains(tpe)
        }
      (if (request.sources) fetchSources(resolution, artifacts) else artifacts)
        .map(toResolvedArtifact)
    } catch {
      case e: Exception =>
        throw RuntimeException(MavenResolverWorkerImpl.describe(e), e)
    }

  override def close(): Unit = engine.close()

  /**
   * One request, translated for Maven Resolver: the root module becomes the
   * CollectRequest (its dependencies and dependency management), the other modules
   * become artifact descriptors, as the projects of a Maven reactor would.
   */
  private final class Resolution(
      request: Request,
      log: Log,
      caches: (RepositoryCache, SessionData)
  ) {
    val session: DefaultRepositorySystemSession = DefaultRepositorySystemSession(engine.session)
    session.setCache(caches._1)
    session.setData(caches._2)
    session.setRepositoryListener(RepositoryLogger(log))
    session.setTransferListener(TransferLogger(log))

    val repositories: Seq[RemoteRepository] = {
      val declared = request.repositories.map { r =>
        val repo = toRemoteRepository(r)
        // Credentials given in the build; a settings.xml <server> with the same id replaces
        // them in resolutionRepositories, as in Maven
        r.credentials.foreach { c =>
          if (c.headers.nonEmpty)
            session.setConfigProperty(
              s"${ConfigurationProperties.HTTP_HEADERS}.${repo.getId}",
              c.headers.toMap.asJava
            )
        }
        r.credentials.fold(repo) { c =>
          val auth = AuthenticationBuilder().addUsername(c.username)
          c.password.foreach(auth.addPassword)
          RemoteRepository.Builder(repo).setAuthentication(auth.build()).build()
        }
      }
      engine.resolutionRepositories(engine.profileRepositories ++ declared)
    }

    private val forced: Map[String, String] =
      request.forced.map(d => ga(d.groupId, d.artifactId) -> d.version).toMap
    private val globalExclusions =
      request.exclusions.map((g, a) => Exclusion(g, a, "*", "*"))

    private val modules: Map[String, Module] =
      (request.modules :+ request.root).map(m => ga(m.groupId, m.artifactId) -> m).toMap

    def isModule(a: Artifact): Boolean = modules.contains(ga(a.getGroupId, a.getArtifactId))

    // A module's version includes a digest of its content (and of the modules it depends
    // on), so that Maven Resolver never mixes up two states of a module in its caches
    private val digests = mutable.Map.empty[String, String]
    private def digest(key: String): String = digests.getOrElse(
      key, {
        val m = modules(key)
        val upstream = (m.dependencies.map(d => ga(d.groupId, d.artifactId)) ++ m.bomModules)
          .filter(modules.contains)
          .map(digest)
        val bytes = MessageDigest.getInstance("SHA-256")
          .digest((m.toString +: upstream).mkString("\n").getBytes(StandardCharsets.UTF_8))
        val d = bytes.take(8).map("%02x".format(_)).mkString
        digests(key) = d
        d
      }
    )
    private def moduleVersion(key: String): String = s"${modules(key).version}-${digest(key)}"

    /**
     * The dependency management of `m`: its own entries, then those of its BOM modules,
     * then those of its BOMs, the first entry for an artifact winning (Maven's order for
     * `<dependencyManagement>` and imported BOMs). Keyed like Maven:
     * `groupId:artifactId:classifier:extension`.
     */
    private def managedOf(m: Module): mutable.LinkedHashMap[String, Dependency] = {
      val managed = mutable.LinkedHashMap.empty[String, Dependency]
      def add(d: Dependency) = managed.getOrElseUpdate(managementKey(d.getArtifact), d)
      m.managed.foreach(d => add(toDependency(session, d)))
      m.bomModules.foreach(key => managedOf(modules(key)).values.foreach(add))
      m.boms.foreach { bom =>
        // A BOM is a POM whose <dependencyManagement> (with its own imports resolved by
        // the model builder) is imported; Maven Resolver has no "import" scope itself.
        val bomArtifact = DefaultArtifact(bom.groupId, bom.artifactId, "", "pom", bom.version)
        engine.system
          .readArtifactDescriptor(
            session,
            ArtifactDescriptorRequest(bomArtifact, repositories.asJava, null)
          )
          .getManagedDependencies.asScala.foreach(add)
      }
      managed
    }

    /**
     * The dependencies `m` declares, completed from its dependency management as Maven's
     * model builder does for a POM: a missing version is taken from there and the
     * exclusions of the managed entry are added. For the root (`isRoot`), forced versions
     * replace declared ones; deeper in the graph they apply as the root's dependency
     * management (so a module's descriptor does not depend on the module resolved).
     */
    private def dependenciesOf(
        m: Module,
        managed: mutable.LinkedHashMap[String, Dependency],
        isRoot: Boolean
    ): Seq[Dependency] =
      m.dependencies.map { d =>
        val key = ga(d.groupId, d.artifactId)
        if (modules.contains(key)) toDependency(session, d.copy(version = moduleVersion(key)))
        else {
          val dep = toDependency(session, d)
          val md = managed.get(managementKey(dep.getArtifact))
          val version = forced.get(key).filter(_ => isRoot)
            .orElse(Option.when(d.version.nonEmpty)(d.version))
            .orElse(md.map(_.getArtifact.getVersion))
            .getOrElse(throw IllegalArgumentException(
              s"No version for ${d.groupId}:${d.artifactId}: it is neither declared " +
                "nor managed by depManagement or a BOM"
            ))
          val exclusions =
            (dep.getExclusions.asScala ++ md.toSeq.flatMap(_.getExclusions.asScala)).toSeq.distinct
          dep.setArtifact(dep.getArtifact.setVersion(version)).setExclusions(exclusions.asJava)
        }
      }

    session.setConfigProperty(
      MavenResolverEngine.SyntheticDescriptorsKey,
      request.modules.map { m =>
        val key = ga(m.groupId, m.artifactId)
        val managed = managedOf(m)
        MavenResolverEngine.syntheticDescriptorKey(m.groupId, m.artifactId, moduleVersion(key)) ->
          MavenResolverEngine.SyntheticDescriptor(
            dependencies = dependenciesOf(m, managed, isRoot = false),
            managed = managed.values.toSeq
          )
      }.toMap
    )

    val collectRequest: CollectRequest = {
      val root = request.root
      val managed = managedOf(root)
      val c = CollectRequest()
      c.setRootArtifact(DefaultArtifact(
        root.groupId,
        root.artifactId,
        "",
        "pom",
        moduleVersion(ga(root.groupId, root.artifactId))
      ))
      repositories.foreach(c.addRepository)
      // Forced versions are managed versions that take precedence over all others; the
      // dependency management of the root applies to the whole graph below it
      request.forced.foreach(d => c.addManagedDependency(toDependency(session, d)))
      managed.values.foreach(c.addManagedDependency)
      dependenciesOf(root, managed, isRoot = true)
        .filterNot(d => globalExclusions.exists(e => excludes(e, d.getArtifact)))
        .map(d => d.setExclusions((d.getExclusions.asScala.toSeq ++ globalExclusions).asJava))
        .foreach(c.addDependency)
      c
    }
  }

  private def ga(groupId: String, artifactId: String) = s"$groupId:$artifactId"

  /**
   * The repository cache and session data, shared by the resolutions of one Mill command,
   * like the session of one `mvn` invocation: a resolution that starts while others run,
   * or within [[Caches.IdleNanos]] of the last one, reuses them; a later one starts afresh,
   * so that artifacts changed between commands (a re-installed SNAPSHOT, a new local
   * file) are seen. A new worker (settings change) starts afresh too.
   *
   * Mill gives a worker no command boundary, hence the timer: two commands less than
   * 2 s apart (such as in watch mode) share the caches, and resolutions of one command
   * more than 2 s apart do not (they only lose the cache). A dropped cache also drops the
   * HTTP transport's connection pools without closing them; they are garbage-collected.
   */
  private object Caches {
    val IdleNanos: Long = 2_000_000_000L
    private var cache: RepositoryCache = DefaultRepositoryCache()
    private var data: SessionData = DefaultSessionData()
    private var active = 0
    private var idleSince = System.nanoTime()

    def acquire(): (RepositoryCache, SessionData) = synchronized {
      if (active == 0 && System.nanoTime() - idleSince > IdleNanos) {
        cache = DefaultRepositoryCache()
        data = DefaultSessionData()
      }
      active += 1
      (cache, data)
    }

    def release(): Unit = synchronized {
      active -= 1
      if (active == 0) {
        idleSince = System.nanoTime()
        // no reference to the logger of a finished command
        WorkerLogging.current = WorkerLogging.NoLog
      }
    }
  }

  /** Reports what `mvn` reports as warnings about POMs and metadata. */
  private final class RepositoryLogger(log: Log) extends AbstractRepositoryListener {
    override def artifactDescriptorInvalid(event: RepositoryEvent): Unit =
      log.warn(
        s"The POM for ${event.getArtifact} is invalid, transitive dependencies (if any) " +
          s"will not be available: ${Option(event.getException).fold("")(_.getMessage)}"
      )
    override def artifactDescriptorMissing(event: RepositoryEvent): Unit =
      log.warn(
        s"The POM for ${event.getArtifact} is missing, no dependency information available"
      )
    override def metadataInvalid(event: RepositoryEvent): Unit =
      log.warn(
        s"Invalid metadata ${event.getMetadata}: " +
          Option(event.getException).fold("")(_.getMessage)
      )
  }

  /**
   * Downloads: progress in the ticker, each download at debug level, checksum warnings. They
   * name the repository id and the path, not the URL, which can hold a `${env.X}` value
   * (a token) and would be written to the task's log file under `out/`.
   */
  private final class TransferLogger(log: Log) extends AbstractTransferListener {
    private def resource(event: TransferEvent) =
      s"${event.getResource.getRepositoryId}: ${event.getResource.getResourceName}"
    override def transferInitiated(event: TransferEvent): Unit =
      log.ticker(s"Downloading from ${resource(event)}")
    override def transferSucceeded(event: TransferEvent): Unit =
      log.debug(s"Downloaded from ${resource(event)} (${event.getTransferredBytes} bytes)")
    override def transferCorrupted(event: TransferEvent): Unit =
      log.warn(
        Option(event.getException).fold(s"Corrupted download from ${resource(event)}")(_.getMessage)
      )
  }

  private def excludes(e: Exclusion, a: Artifact): Boolean =
    (e.getGroupId == "*" || e.getGroupId == a.getGroupId) &&
      (e.getArtifactId == "*" || e.getArtifactId == a.getArtifactId)

  private def managementKey(a: Artifact): String =
    s"${a.getGroupId}:${a.getArtifactId}:${a.getClassifier}:${a.getExtension}"

  /**
   * The source jars of `artifacts`, resolved together; artifacts without one are skipped
   * (as with Coursier), any other failure (network, checksum) fails the resolution.
   */
  private def fetchSources(resolution: Resolution, artifacts: Seq[Artifact]): Seq[Artifact] = {
    val requests = artifacts.map { a =>
      val sourceArtifact =
        DefaultArtifact(a.getGroupId, a.getArtifactId, "sources", "jar", a.getVersion)
      ArtifactRequest(sourceArtifact, resolution.repositories.asJava, null)
    }
    val results =
      try engine.system.resolveArtifacts(resolution.session, requests.asJava).asScala.toSeq
      catch { case e: ArtifactResolutionException => e.getResults.asScala.toSeq }
    results.flatMap { r =>
      if (r.isResolved) Some(r.getArtifact)
      else if (r.getExceptions.asScala.forall(_.isInstanceOf[ArtifactNotFoundException])) None
      else throw r.getExceptions.asScala.head
    }
  }

  private def toResolvedArtifact(a: Artifact): ResolvedArtifact =
    ResolvedArtifact(
      groupId = a.getGroupId,
      artifactId = a.getArtifactId,
      version = a.getVersion,
      classifier = Option(a.getClassifier).getOrElse(""),
      extension = a.getExtension,
      path = a.getPath.toAbsolutePath.toString
    )

  /**
   * The Maven Resolver dependency for `dep`. Its type goes through the session's artifact
   * type registry like a POM's `<type>`: `test-jar` is the `tests` classifier of the jar.
   */
  private def toDependency(
      session: RepositorySystemSession,
      dep: MavenResolverSupport.Dependency
  ): Dependency = {
    val tpe = if (dep.`type`.isEmpty) "jar" else dep.`type`
    val stereotype =
      Option(session.getArtifactTypeRegistry.get(tpe)).getOrElse(DefaultArtifactType(tpe))
    val classifier = if (dep.classifier.nonEmpty) dep.classifier else stereotype.getClassifier
    val artifact = DefaultArtifact(
      dep.groupId,
      dep.artifactId,
      classifier,
      stereotype.getExtension,
      dep.version,
      null,
      stereotype
    )
    val exclusions = dep.exclusions.map { case (g, a) => Exclusion(g, a, "*", "*") }
    val scope = if (dep.scope.isEmpty) JavaScopes.COMPILE else dep.scope
    Dependency(artifact, scope, dep.optional, exclusions.asJava)
  }

  private def toRemoteRepository(repo: Repository): RemoteRepository =
    RemoteRepository.Builder(engine.repositoryId(repo.url), "default", repo.url).build()
}

object MavenResolverWorkerImpl {

  /**
   * The message of `e`, the distinct messages of its causes, and the root cause
   * with its exception class.
   *
   * Maven Resolver wraps the actual failure (unknown host, PKIX, HTTP 407, ...)
   * several levels deep; the top-level message alone is only
   * "Failed to collect dependencies at <artifact>", and the root cause's message
   * can be a bare host name (`UnknownHostException`). The caller turns the
   * message into a task failure and drops the exception, so all of it must be
   * in the message.
   */
  private[impl] def describe(e: Throwable): String = {
    val chain = mutable.ArrayBuffer.empty[Throwable]
    val visited = mutable.Set.empty[Throwable]
    var t: Throwable = e
    while (t != null && visited.add(t)) {
      chain += t
      t = t.getCause
    }
    val parts = mutable.ArrayBuffer.empty[String]
    def add(m: String): Unit =
      if (m.nonEmpty && !parts.exists(_.contains(m))) parts += m
    chain.init.foreach(c => add(Option(c.getMessage).fold("")(_.trim)))
    add(chain.last.toString.trim)
    parts.mkString(": caused by: ")
  }
}
