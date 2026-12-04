package mill.javalib

import mill.*
import mill.api.{BuildCtx, Discover, ExternalModule}
import mill.javalib.internal.MavenResolverSupport
import mill.javalib.internal.MavenResolverSupport.SessionConfig
import mill.util.Jvm
import upickle.implicits.namedTuples.default.given

/**
 * The Maven Resolver worker of the build (`mill-resolver-backend: maven`): one classloader,
 * one `RepositorySystem` and one session for all modules. Only the classpath tasks of
 * modules on the Maven backend use it.
 */
private[mill] object MavenResolverWorkerModule extends ExternalModule with CoursierModule {
  lazy val millDiscover = Discover[this.type]

  def workerClasspath: T[Seq[PathRef]] = Task {
    defaultResolver().classpath(Seq(
      Dep.millProjectModule("mill-libs-javalib-maven-resolver-worker")
    ))
  }

  /**
   * What the worker's session depends on: the settings files and the local repository (see
   * [[sessionConfig]]), offline mode, the names of the environment variables the settings
   * files refer to as `${env.X}`, and the modification times of the settings files and of
   * settings-security.xml. A `Task.Input`, so that a change recreates the worker (its
   * session is built once). Its value is stored under `out/`, so it holds nothing derived
   * from the values of these variables (often repository passwords or tokens): they reach
   * the worker with each resolution, see [[environment]].
   */
  def sessionInputs: T[(
      userSettings: Option[String],
      globalSettings: Option[String],
      localRepository: String,
      offline: Boolean,
      environmentNames: Seq[String],
      fileTimes: Seq[Long]
  )] =
    Task.Input {
      val config =
        try sessionConfig(sys.props.toMap, Task.env, os.home, BuildCtx.workspaceRoot, Task.offline)
        catch { case e: IllegalArgumentException => Task.fail(e.getMessage) }
      for {
        name <- referencedEnvironment(config)
        if !Task.env.contains(name) && sys.env.contains(name)
      } Task.log.warn(
        s"settings.xml refers to $${env.$name}, which is not set in the environment of this " +
          "command; the Maven Resolver backend takes the value of the Mill daemon's environment"
      )
      // Maven's LegacyDispatcher reads -Dsettings.security itself, relative to the daemon's
      // working directory, which is not the workspace
      val securityFile = sys.props.get("settings.security") match {
        case Some(p) if !java.nio.file.Paths.get(p).isAbsolute =>
          Task.fail(
            s"-Dsettings.security must be an absolute path with the Maven Resolver backend: $p" +
              s" (in .mill-jvm-opts: -Dsettings.security=$$WORKSPACE/$p)"
          )
        case Some(p) => os.Path(p)
        case None => os.home / ".m2" / "settings-security.xml"
      }
      val files = Seq(config.userSettingsPath, config.globalSettingsPath).flatten.map(os.Path(_)) :+
        securityFile
      (
        userSettings = config.userSettingsPath,
        globalSettings = config.globalSettingsPath,
        localRepository = config.localRepositoryPath,
        offline = config.offline,
        environmentNames = config.environment.keys.toSeq.sorted,
        fileTimes = files.map(p => if (os.exists(p)) os.mtime(p) else 0L)
      )
    }

  /**
   * The values of the variables of [[sessionInputs]] in this command's environment. An
   * anonymous task, so they are not stored under `out/` and do not invalidate tasks.
   */
  def environment: Task[Map[String, String]] = Task.Anon {
    sessionInputs().environmentNames.flatMap(name => Task.env.get(name).map(name -> _)).toMap
  }

  /**
   * The worker owns its classloader: the worker implementation is closed first and the
   * classloader after it. With the classloader as a separate `Task.Worker`, Mill could
   * close the classloader before the worker, and the worker's `close()` then failed with
   * `NoClassDefFoundError: org/eclipse/aether/MultiRuntimeException`.
   */
  def worker: Task.Worker[ResolverWorker] = Task.Worker {
    val classPath = workerClasspath().map(_.path)
    val in = sessionInputs()
    val config = SessionConfig(
      in.localRepository,
      in.userSettings,
      in.globalSettings,
      in.offline,
      environment()
    )
    // Isolated from Mill's own classpath: only the API types and the Scala library are
    // shared. With Mill's classloader as parent, Maven's model reader linked against the
    // daemon's plexus-utils 4.x and failed with a LinkageError/NoClassDefFoundError for
    // org.codehaus.plexus.util.xml.XmlStreamReader inside a resolver pool thread, which
    // Maven Resolver's BF collector does not propagate, so resolution hung forever.
    val classLoader = Jvm.createClassLoader(
      classPath = classPath,
      parent = null,
      sharedLoader = getClass.getClassLoader,
      sharedPrefixes = Seq("mill.javalib.internal.MavenResolverSupport", "scala.")
    )
    try ResolverWorker(config, classLoader)
    catch {
      case e: Throwable =>
        classLoader.close()
        throw e
    }
  }

  /**
   * Where the Maven backend finds its configuration, following Maven:
   *  - user settings: `-Dmaven.user.settings=<file>` (Maven 4's property, the `-s`
   *    equivalent; an error if the file does not exist), else `~/.m2/settings.xml` if it
   *    exists
   *  - global settings: `-Dmaven.installation.settings=<file>` (an error if it does not
   *    exist), else `$MAVEN_HOME/conf/settings.xml` (or `$M2_HOME`) if it exists
   *  - local repository: `-Dmaven.repo.local=<dir>`; empty means `<localRepository>`
   *    from settings.xml, else `~/.m2/repository` (decided by the worker)
   *
   * The properties are read in the Mill daemon, i.e. set them via `mill-jvm-opts`; relative
   * paths are relative to the workspace. `env` is the environment of the Mill command;
   * the variables settings.xml refers to as `${env.X}` are passed on for interpolation.
   */
  def sessionConfig(
      props: Map[String, String],
      env: Map[String, String],
      home: os.Path,
      workspace: os.Path,
      offline: Boolean
  ): SessionConfig = {
    def existing(p: os.Path) = Option.when(os.isFile(p))(p.toString)
    def path(s: String) = os.Path(s, workspace)
    def explicit(property: String, kind: String) = props.get(property).map { p =>
      if (!os.isFile(path(p)))
        throw IllegalArgumentException(
          s"The specified $kind settings file does not exist: ${path(p)} (-D$property)"
        )
      path(p).toString
    }
    val userSettings = explicit("maven.user.settings", "user")
      .orElse(existing(home / ".m2" / "settings.xml"))
    val globalSettings = explicit("maven.installation.settings", "installation")
      .orElse(
        env.get("MAVEN_HOME").orElse(env.get("M2_HOME"))
          .flatMap(h => existing(path(h) / "conf" / "settings.xml"))
      )
    val config = SessionConfig(
      localRepositoryPath = props.get("maven.repo.local").map(path(_).toString).getOrElse(""),
      userSettingsPath = userSettings,
      globalSettingsPath = globalSettings,
      offline = offline,
      environment = Map.empty
    )
    config.copy(environment =
      referencedEnvironment(config).flatMap(n => env.get(n).map(n -> _)).toMap
    )
  }

  /** The names of the environment variables the settings files refer to as `${env.X}`. */
  private def referencedEnvironment(config: SessionConfig): Seq[String] =
    Seq(config.userSettingsPath, config.globalSettingsPath).flatten
      .map(os.Path(_))
      .filter(os.isFile)
      .flatMap(p => """\$\{env\.([A-Za-z0-9_.]+)\}""".r.findAllMatchIn(os.read(p)).map(_.group(1)))
      .distinct

  /**
   * The implementation in `classLoader`, for the `${env.X}` values of the latest
   * resolution: a resolution with other values (a later command's) gets a new
   * implementation. Closes `classLoader` after the implementation.
   */
  private[mill] final class ResolverWorker(
      config: SessionConfig,
      classLoader: java.net.URLClassLoader
  ) extends AutoCloseable {
    private var current = (config.environment, create(config.environment))

    private def create(environment: Map[String, String]): MavenResolverSupport.Api =
      try classLoader
          .loadClass("mill.javalib.maven.resolver.worker.impl.MavenResolverWorkerImpl")
          .getConstructor(classOf[SessionConfig])
          .newInstance(config.copy(environment = environment))
          .asInstanceOf[MavenResolverSupport.Api]
      catch {
        // the worker's own exception (such as an invalid settings.xml), not the reflection one
        case e: java.lang.reflect.InvocationTargetException if e.getCause != null =>
          throw e.getCause
      }

    private def impl(environment: Map[String, String]) = synchronized {
      if (environment != current._1) {
        val next = create(environment)
        current._2.close()
        current = (environment, next)
      }
      current._2
    }

    def resolve(
        request: MavenResolverSupport.Request,
        environment: Map[String, String],
        log: MavenResolverSupport.Log
    ): Seq[MavenResolverSupport.ResolvedArtifact] = impl(environment).resolve(request, log)
    def tree(
        request: MavenResolverSupport.Request,
        environment: Map[String, String],
        log: MavenResolverSupport.Log
    ): Seq[MavenResolverSupport.TreeNode] = impl(environment).tree(request, log)
    def close(): Unit =
      try synchronized(current._2.close())
      finally classLoader.close()
  }
}
