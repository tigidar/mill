package mill.javalib.internal

import mill.api.daemon.internal.internal

/**
 * API between Mill and the Maven Resolver worker, which runs in its own classloader.
 *
 * Only these types (and the Scala library) are shared between the two classloaders: no
 * Coursier types, no Maven Resolver types.
 */
@internal
object MavenResolverSupport {

  trait Api extends AutoCloseable {

    /**
     * Resolves `request` and returns the resolved artifacts, in classpath order.
     * Messages of the resolution (downloads, warnings) go to `log`.
     */
    def resolve(request: Request, log: Log): Seq[ResolvedArtifact]

    /**
     * The dependency graph of `request` after conflict resolution (the children of its
     * root module), without resolving artifacts.
     */
    def tree(request: Request, log: Log): Seq[TreeNode]
  }

  /** Where the worker reports to; backed by the logger of the task that resolves. */
  trait Log {
    def debug(msg: String): Unit
    def warn(msg: String): Unit

    /** A transient status message, such as the download in progress. */
    def ticker(msg: String): Unit
  }

  /** Session settings, fixed for the lifetime of a worker. */
  case class SessionConfig(
      /** Maven local repository; empty: `<localRepository>` of settings.xml, else `~/.m2/repository` */
      localRepositoryPath: String,
      userSettingsPath: Option[String],
      globalSettingsPath: Option[String],
      offline: Boolean,
      /** The variables of the Mill command's environment that settings.xml refers to */
      environment: Map[String, String]
  )

  case class Dependency(
      groupId: String,
      artifactId: String,
      /** Empty if the version comes from dependency management or a BOM */
      version: String,
      classifier: String,
      /** Maven artifact type such as `jar` or `test-jar`; empty means `jar` */
      `type`: String,
      /** Maven scope: `compile`, `provided` or `runtime`; empty means `compile` */
      scope: String,
      optional: Boolean,
      exclusions: Seq[(String, String)]
  )

  case class Bom(groupId: String, artifactId: String, version: String)

  /**
   * A Maven repository; the worker gives it its id (see `MavenResolverEngine.repositoryId`).
   * `credentials` come from the build (`MavenRepository.authentication`); settings.xml
   * `<server>` entries for the repository's id take precedence, as in Maven.
   */
  case class Repository(url: String, credentials: Option[Credentials] = None)

  /** Credentials for a repository; `toString` does not show them. */
  case class Credentials(
      username: String,
      password: Option[String],
      headers: Seq[(String, String)]
  ) {
    override def toString: String = s"Credentials($username, ***)"
  }

  /**
   * A Mill module as Maven sees it, i.e. what its POM would declare. The module resolved
   * is the root of a request; the modules it depends on (`moduleDeps` & co.) are in the
   * request's `modules` and are referenced by their coordinates, like the modules of a
   * Maven reactor.
   */
  case class Module(
      groupId: String,
      artifactId: String,
      version: String,
      /** `compile`/`provided`/`runtime` dependencies, other modules included */
      dependencies: Seq[Dependency],
      /** `depManagement`, in declaration order */
      managed: Seq[Dependency],
      /** `bomMvnDeps`, imported in declaration order after `managed` */
      boms: Seq[Bom],
      /** `groupId:artifactId` of the modules in `bomModuleDeps`, imported before `boms` */
      bomModules: Seq[String]
  )

  case class Request(
      root: Module,
      modules: Seq[Module],
      /**
       * Versions forced on the whole graph (`Dep#forceVersion` of the root module, the
       * forced versions of `resolutionParams`, such as `ScalaModule`'s Scala artifacts)
       */
      forced: Seq[Dependency],
      /** Exclusions applied to the whole graph (`resolutionParams`) */
      exclusions: Seq[(String, String)],
      repositories: Seq[Repository],
      /**
       * The classpath to resolve, in Maven's terms: `compile` (dependencies in the
       * `compile`, `provided` and `system` scopes, like `mvn compile`) or `runtime`
       * (`compile` and `runtime` scopes).
       */
      classpath: String,
      /** Artifact types that go on the classpath, such as `jar` and `bundle` */
      artifactTypes: Set[String],
      /** `true`: the source jars of the resolved artifacts instead of the artifacts */
      sources: Boolean
  )

  case class ResolvedArtifact(
      groupId: String,
      artifactId: String,
      version: String,
      classifier: String,
      extension: String,
      path: String
  )

  case class TreeNode(
      groupId: String,
      artifactId: String,
      version: String,
      classifier: String,
      /** The scope on the classpath, derived like Maven derives transitive scopes */
      scope: String,
      /** The version before dependency management changed it; empty if unchanged */
      premanagedVersion: String,
      /** `true` for a Mill module of the request */
      module: Boolean,
      children: Seq[TreeNode]
  )
}
