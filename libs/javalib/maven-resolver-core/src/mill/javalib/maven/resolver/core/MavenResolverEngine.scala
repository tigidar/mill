package mill.javalib.maven.resolver.core

import org.apache.maven.settings.{Server, Settings}
import org.eclipse.aether.{
  ConfigurationProperties,
  DefaultRepositorySystemSession,
  RepositorySystem,
  RepositorySystemSession
}
import org.eclipse.aether.collection.CollectRequest
import org.eclipse.aether.graph.{Dependency, DependencyFilter}
import org.eclipse.aether.impl.ArtifactDescriptorReader
import org.eclipse.aether.repository.{LocalRepository, RemoteRepository, RepositoryPolicy}
import org.eclipse.aether.spi.connector.checksum.{ChecksumPolicy, ChecksumPolicyProvider}
import org.eclipse.aether.transfer.{ChecksumFailureException, TransferResource}
import org.eclipse.aether.resolution.{
  ArtifactDescriptorRequest,
  ArtifactDescriptorResult,
  DependencyRequest,
  DependencyResult
}
import org.eclipse.aether.supplier.{RepositorySystemSupplier, SessionBuilderSupplier}
import org.eclipse.aether.util.repository.{
  AuthenticationBuilder,
  DefaultMirrorSelector,
  DefaultProxySelector
}

import java.io.File
import java.nio.file.Paths
import scala.annotation.nowarn
import scala.jdk.CollectionConverters.*

/**
 * A Maven Resolver repository system and session configured like Maven 3 (scopes, conflict
 * resolution, artifact types) plus settings.xml (mirrors, servers, proxies, local
 * repository), with a checksum policy that fails on mismatches and without the
 * repositories declared in dependency POMs.
 *
 * The session is created once and made read-only; each resolution works on a copy of it.
 *
 * @param profileRepositories the repositories of the active settings.xml profiles, which
 *   Maven uses for every project. As in `mvn`, they go before the build's repositories
 *   through [[resolutionRepositories]] (mirrors, `<server>` credentials and proxies apply),
 *   so a profile repository with the id `central` replaces Maven Central; a build
 *   repository with the same URL has the same id and is not duplicated.
 */
final class MavenResolverEngine private (
    val system: RepositorySystem,
    val session: RepositorySystemSession,
    val profileRepositories: Seq[RemoteRepository]
) extends AutoCloseable {

  /**
   * Turn repositories declared by the build into the repositories to resolve against:
   * applies the settings.xml mirrors, then the `<server>` credentials and `<proxy>`
   * entries (the session selectors), as Maven does for a project's repositories. The
   * selectors are applied automatically only to repositories found in POMs, not to the
   * repositories of a CollectRequest/ArtifactRequest.
   */
  def resolutionRepositories(repositories: Seq[RemoteRepository]): Seq[RemoteRepository] =
    system.newResolutionRepositories(session, repositories.asJava).asScala.toSeq

  /**
   * The id a repository with this URL gets: `central` for Maven Central, the id of an
   * active settings.xml profile repository with the same URL (the id `<server>`
   * credentials are looked up by), else [[MavenResolverEngine.urlRepositoryId]].
   */
  def repositoryId(url: String): String = {
    val normalized = MavenResolverEngine.normalizeUrl(url)
    if (MavenResolverEngine.centralUrls.contains(normalized)) "central"
    else profileRepositories
      .find(r => MavenResolverEngine.normalizeUrl(r.getUrl) == normalized)
      .map(_.getId)
      .getOrElse(MavenResolverEngine.urlRepositoryId(url))
  }

  /**
   * Execute a dependency resolution request in `requestSession` (the [[session]] or a copy
   * of it), keeping the dependencies `filter` accepts.
   */
  def resolve(
      requestSession: RepositorySystemSession,
      collectRequest: CollectRequest,
      filter: DependencyFilter
  ): DependencyResult =
    system.resolveDependencies(
      requestSession,
      DependencyRequest().setCollectRequest(collectRequest).setFilter(filter)
    )

  override def close(): Unit = system.close()
}

object MavenResolverEngine {

  /**
   * An engine for the given local repository (empty: `<localRepository>` of settings.xml,
   * else `~/.m2/repository`), settings files, offline mode, and the values of the
   * environment variables that the settings files refer to as `${env.X}`. Loads the
   * settings, applies their mirrors, credentials and proxies, and makes the session
   * read-only.
   */
  def apply(
      localRepositoryPath: String,
      userSettingsPath: Option[String] = None,
      globalSettingsPath: Option[String] = None,
      offline: Boolean = false,
      environment: Map[String, String] = Map.empty
  ): MavenResolverEngine = {
    val system = Supplier().get()
    val settings = SettingsXmlReader.decryptPasswords(
      SettingsXmlReader.loadRawSettings(userSettingsPath, globalSettingsPath, environment)
    )
    val session =
      createSession(system, localRepository(localRepositoryPath, settings), offline, settings)
    val profileRepositories = SettingsXmlReader.profileRepositories(settings).map { r =>
      RemoteRepository.Builder(r.getId, r.getLayout, r.getUrl)
        .setReleasePolicy(policy(r.getReleases))
        .setSnapshotPolicy(policy(r.getSnapshots))
        .build()
    }
    new MavenResolverEngine(system, session, profileRepositories)
  }

  // A profile repository's policy, with Maven's defaults; the session's checksum policy
  // takes precedence
  private def policy(p: org.apache.maven.settings.RepositoryPolicy) = RepositoryPolicy(
    p == null || p.isEnabled,
    Option(p).flatMap(p => Option(p.getUpdatePolicy)).getOrElse(
      RepositoryPolicy.UPDATE_POLICY_DAILY
    ),
    RepositoryPolicy.CHECKSUM_POLICY_WARN
  )

  /**
   * Session config property: a `Map[String, SyntheticDescriptor]` keyed by
   * `groupId:artifactId:version`. The artifact descriptor reader returns these instead of
   * reading a POM; Mill describes its modules this way.
   */
  val SyntheticDescriptorsKey = "mill.maven.resolver.syntheticDescriptors"

  /** The dependencies and dependency management of an artifact that has no POM. */
  final case class SyntheticDescriptor(dependencies: Seq[Dependency], managed: Seq[Dependency])

  def syntheticDescriptorKey(groupId: String, artifactId: String, version: String): String =
    s"$groupId:$artifactId:$version"

  /**
   * The `fail` checksum policy as Coursier applies it: a checksum that does not match fails
   * the download, a repository without checksum files (such as a directory filled by
   * `mvn install`) is accepted. Maven Resolver's own `fail` policy also rejects the latter.
   */
  private final class FailOnMismatchChecksumPolicy extends ChecksumPolicy {
    def onChecksumMatch(algorithm: String, kind: ChecksumPolicy.ChecksumKind): Boolean = true
    def onChecksumMismatch(
        algorithm: String,
        kind: ChecksumPolicy.ChecksumKind,
        exception: ChecksumFailureException
    ): Unit = throw exception
    // A checksum file that could not be read: the next algorithm is tried
    def onChecksumError(
        algorithm: String,
        kind: ChecksumPolicy.ChecksumKind,
        exception: ChecksumFailureException
    ): Unit = ()
    def onNoMoreChecksums(): Unit = ()
    def onTransferRetry(): Unit = ()
    def onTransferChecksumFailure(exception: ChecksumFailureException): Boolean = false
  }

  /**
   * Maven Resolver's Maven 3 repository system, with [[SyntheticDescriptorsKey]] support and
   * [[FailOnMismatchChecksumPolicy]] for the `fail` checksum policy.
   */
  private final class Supplier extends RepositorySystemSupplier {
    override protected def createChecksumPolicyProvider(): ChecksumPolicyProvider = {
      val delegate = super.createChecksumPolicyProvider()
      new ChecksumPolicyProvider {
        def newChecksumPolicy(
            session: RepositorySystemSession,
            repository: RemoteRepository,
            resource: TransferResource,
            policy: String
        ): ChecksumPolicy =
          if (policy == RepositoryPolicy.CHECKSUM_POLICY_FAIL) FailOnMismatchChecksumPolicy()
          else delegate.newChecksumPolicy(session, repository, resource, policy)
        def getEffectiveChecksumPolicy(
            session: RepositorySystemSession,
            policy1: String,
            policy2: String
        ): String = delegate.getEffectiveChecksumPolicy(session, policy1, policy2)
      }
    }

    override protected def createArtifactDescriptorReader(): ArtifactDescriptorReader = {
      val delegate = super.createArtifactDescriptorReader()
      (session: RepositorySystemSession, request: ArtifactDescriptorRequest) =>
        val a = request.getArtifact
        val synthetic = session.getConfigProperties.get(SyntheticDescriptorsKey) match {
          case descriptors: Map[?, ?] =>
            descriptors.asInstanceOf[Map[String, SyntheticDescriptor]]
              .get(syntheticDescriptorKey(a.getGroupId, a.getArtifactId, a.getVersion))
          case _ => None
        }
        synthetic match {
          case Some(d) =>
            ArtifactDescriptorResult(request)
              .setArtifact(request.getArtifact)
              .setDependencies(d.dependencies.asJava)
              .setManagedDependencies(d.managed.asJava)
              .setRepositories(request.getRepositories)
          case _ => delegate.readArtifactDescriptor(session, request)
        }
    }
  }

  private val centralUrls =
    Set("https://repo1.maven.org/maven2", "https://repo.maven.apache.org/maven2")

  private def normalizeUrl(url: String): String =
    url.trim.stripSuffix("/").replaceFirst("^http://", "https://")

  /**
   * A stable id for a repository that only has a URL: a readable prefix of the URL plus a
   * hash of the whole URL. Maven Resolver merges repositories with the same id (keeping
   * the first), so the id must differ for every URL; a prefix alone does not, e.g.
   * `https://nexus.example.com/repository/maven-releases` and `.../maven-snapshots`.
   */
  private[core] def urlRepositoryId(url: String): String = {
    val trimmed = url.trim.stripSuffix("/")
    val readable = trimmed.replaceFirst("^[a-zA-Z]+://", "").replaceAll("[^a-zA-Z0-9.]+", "_")
    val digest = java.security.MessageDigest.getInstance("SHA-256")
      .digest(trimmed.getBytes(java.nio.charset.StandardCharsets.UTF_8))
    s"${readable.take(40)}-${digest.take(4).map("%02x".format(_)).mkString}"
  }

  /**
   * Local repository: `localRepositoryPath` if set, else `<localRepository>` from
   * settings.xml, else `${user.home}/.m2/repository` (Maven's order, with
   * `-Dmaven.repo.local` mapped to `localRepositoryPath` by the caller).
   */
  private def localRepository(localRepositoryPath: String, settings: Settings): String =
    Option(localRepositoryPath).filter(_.nonEmpty)
      .orElse(Option(settings.getLocalRepository).filter(_.nonEmpty))
      .getOrElse(Paths.get(System.getProperty("user.home"), ".m2", "repository").toString)

  private def createSession(
      system: RepositorySystem,
      localRepository: String,
      offline: Boolean,
      settings: Settings
  ): RepositorySystemSession = {
    // DefaultRepositorySystemSession is deprecated for RepositorySystem.createSessionBuilder().
    // An earlier note said that the builder fails in the worker; that was observed before
    // the worker had its own classloader (it then linked against Mill's plexus-utils 4.x),
    // and createSessionBuilder() works in a plain classloader. Moving to it means setting
    // the session up through the builder API and closing the session it returns; not done.
    @nowarn("msg=deprecated")
    val session = DefaultRepositorySystemSession()

    session.setLocalRepositoryManager(
      system.newLocalRepositoryManager(session, LocalRepository(File(localRepository)))
    )

    // Checksum mismatches fail, see [[FailOnMismatchChecksumPolicy]]
    session.setChecksumPolicy(RepositoryPolicy.CHECKSUM_POLICY_FAIL)

    // Classpath order as `mvn` (depth-first pre-order of the dependency tree); Maven
    // Resolver 2 defaults to level order
    session.setConfigProperty("aether.system.dependencyVisitor", "preOrder")

    // Only the repositories of the build (and settings.xml) are contacted, not the
    // <repositories> declared in the POMs of dependencies (`mvn` uses those; Coursier not)
    session.setIgnoreArtifactDescriptorRepositories(true)

    // System properties — required by Maven model builder for profile activation
    // (e.g. java.version for JDK-conditional profiles)
    val sysProps = System.getProperties
    sysProps.stringPropertyNames().asScala.foreach { key =>
      session.setSystemProperty(key, sysProps.getProperty(key))
    }

    session.setOffline(offline)
    // No session update policy (`mvn` sets one for -U/-nsu only): each repository's own
    // `<updatePolicy>` applies, `daily` by default

    // Connection/request timeout defaults
    session.setConfigProperty(
      ConfigurationProperties.CONNECT_TIMEOUT,
      java.lang.Integer.valueOf(30_000)
    )
    session.setConfigProperty(
      ConfigurationProperties.REQUEST_TIMEOUT,
      java.lang.Integer.valueOf(60_000)
    )

    // Dependency graph handling (scopes, selection, conflict resolution, dependency
    // management, artifact types, descriptor policy) exactly as Maven 3 configures it,
    // taken from the resolver's own Maven 3 session supplier rather than assembled by
    // hand. A hand-built selector/transformer chain left losing versions in the graph
    // (several versions of one artifact on the classpath) and had no artifact type
    // registry (so `<type>test-jar</type>` mapped to a `.test-jar` file).
    val maven3 = Maven3Defaults(system)
    session.setScopeManager(maven3.scopeManager0)
    session.setDependencyTraverser(maven3.dependencyTraverser)
    session.setDependencyManager(maven3.dependencyManager)
    session.setDependencySelector(maven3.dependencySelector)
    session.setDependencyGraphTransformer(maven3.dependencyGraphTransformer)
    session.setArtifactTypeRegistry(maven3.artifactTypeRegistry)
    session.setArtifactDescriptorPolicy(maven3.artifactDescriptorPolicy)

    // Apply settings.xml (mirrors, authentication, proxies)
    applyMirrors(session, settings)
    applyAuthentication(session, settings)
    applyProxies(session, settings)

    // Make session read-only — no further mutation allowed
    session.setReadOnly()
    session
  }

  /**
   * Exposes the Maven 3 session components of the resolver's `SessionBuilderSupplier`.
   * `SessionBuilderSupplier.get()` itself is not used because it returns a session builder,
   * see the comment in [[createSession]].
   */
  private final class Maven3Defaults(system: RepositorySystem)
      extends SessionBuilderSupplier(system) {
    def scopeManager0 = scopeManager
    def dependencyTraverser = getDependencyTraverser
    def dependencyManager = getDependencyManager
    def dependencySelector = getDependencySelector
    def dependencyGraphTransformer = getDependencyGraphTransformer
    def artifactTypeRegistry = getArtifactTypeRegistry
    def artifactDescriptorPolicy = getArtifactDescriptorPolicy
  }

  private def applyMirrors(
      session: DefaultRepositorySystemSession,
      settings: Settings
  ): Unit = {
    val mirrorSelector = DefaultMirrorSelector()
    settings.getMirrors.asScala.foreach { mirror =>
      mirrorSelector.add(
        mirror.getId,
        mirror.getUrl,
        mirror.getLayout,
        false, // not a repository manager
        mirror.isBlocked,
        mirror.getMirrorOf,
        mirror.getMirrorOfLayouts
      )
    }
    session.setMirrorSelector(mirrorSelector)
  }

  private def applyAuthentication(
      session: DefaultRepositorySystemSession,
      settings: Settings
  ): Unit = {
    val serverMap: Map[String, Server] =
      settings.getServers.asScala.map(s => s.getId -> s).toMap

    session.setAuthenticationSelector(new org.eclipse.aether.repository.AuthenticationSelector {
      override def getAuthentication(
          repository: RemoteRepository
      ): org.eclipse.aether.repository.Authentication =
        serverMap.get(repository.getId) match {
          case Some(server) =>
            val builder = AuthenticationBuilder()
            Option(server.getUsername).foreach(builder.addUsername)
            Option(server.getPassword).foreach(builder.addPassword)
            Option(server.getPrivateKey).foreach(key =>
              builder.addPrivateKey(key, server.getPassphrase)
            )
            builder.build()
          case None => null
        }
    })
  }

  private def applyProxies(
      session: DefaultRepositorySystemSession,
      settings: Settings
  ): Unit = {
    val proxySelector = DefaultProxySelector()
    settings.getProxies.asScala
      .filter(_.isActive)
      .foreach { proxy =>
        val auth =
          if (proxy.getUsername != null)
            AuthenticationBuilder()
              .addUsername(proxy.getUsername)
              .addPassword(proxy.getPassword)
              .build()
          else null
        proxySelector.add(
          org.eclipse.aether.repository.Proxy(
            proxy.getProtocol,
            proxy.getHost,
            proxy.getPort,
            auth
          ),
          proxy.getNonProxyHosts
        )
      }
    session.setProxySelector(proxySelector)
  }
}
