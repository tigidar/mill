package mill.javalib

import coursier.core.BomDependency
import coursier.maven.MavenRepository
import coursier.params.ResolutionParams
import coursier.{Dependency, Repository}
import mill.api.{BuildCtx, Logger, PathRef, Result, Task}
import mill.javalib.internal.MavenResolverSupport

/**
 * The Maven Resolver backend (`mill-resolver-backend: maven`) on the Mill side: what
 * [[JavaModule]]'s classpath tasks, their sources, the BSP dependency modules and
 * `showMvnDepsTree` do with this backend. It describes the modules for the worker
 * ([[MavenResolverWorkerModule]]) in Maven's terms and turns its answer into Mill types.
 */
private[mill] object MavenBackend {

  /**
   * A module as the Maven backend sees it, i.e. what its POM would declare: its
   * dependencies with their Maven scope (`mvnDeps` and `moduleDeps`: compile,
   * `compileMvnDeps` and `compileModuleDeps`: provided, `runMvnDeps` and `runModuleDeps`:
   * runtime), its `depManagement`, BOMs and BOM modules. Modules are referred to by their
   * Coursier module (`mill-internal:<name>`).
   */
  case class ModuleDescription(
      id: coursier.Module,
      dependencies: Seq[(BoundDep, String)],
      moduleDependencies: Seq[(coursier.Module, String)],
      managed: Seq[BoundDep],
      boms: Seq[BomDependency],
      bomModules: Seq[coursier.Module]
  )

  def description(m: JavaModule): Task[ModuleDescription] = Task.Anon {
    val bind = m.bindDependency()
    def deps(ds: Seq[Dep], scope: String) = ds.map(bind).map(_ -> scope)
    def modules(ms: Seq[JavaModule], scope: String) =
      ms.map(d => JavaModule.mavenBackendModuleId(d) -> scope)
    ModuleDescription(
      id = JavaModule.mavenBackendModuleId(m),
      dependencies = deps(m.mandatoryMvnDeps() ++ m.mvnDeps(), "compile") ++
        deps(m.compileMvnDeps(), "provided") ++ deps(m.runMvnDeps(), "runtime"),
      moduleDependencies = modules(m.moduleDepsChecked, "compile") ++
        modules(m.compileModuleDepsChecked, "provided") ++
        modules(m.runModuleDepsChecked, "runtime"),
      managed = m.depManagement().map(bind),
      boms = m.allBomDeps(),
      bomModules = m.bomModuleDepsChecked.map(JavaModule.mavenBackendModuleId)
    )
  }

  /** The modules `m` depends on, directly or not, in any way (each module visited once). */
  def upstreamModules(m: JavaModule): Seq[JavaModule] = {
    val seen = scala.collection.mutable.LinkedHashSet.empty[JavaModule]
    def visit(module: JavaModule): Unit =
      for {
        d <- module.moduleDepsChecked ++ module.compileModuleDepsChecked ++
          module.runModuleDepsChecked ++ module.bomModuleDepsChecked
        if seen.add(d)
      } visit(d)
    visit(m)
    seen.toSeq
  }

  /** Everything a request for `m` is made of. */
  private case class Inputs(
      worker: MavenResolverWorkerModule.ResolverWorker,
      environment: Map[String, String],
      root: ModuleDescription,
      modules: Seq[ModuleDescription],
      repositories: Seq[Repository],
      mapDependencies: Dependency => Dependency,
      resolutionParams: ResolutionParams,
      resolutionCustomizer: Option[coursier.Resolution => coursier.Resolution],
      checkGradleModules: Boolean,
      artifactTypes: Set[coursier.Type]
  )

  private def inputs(m: JavaModule): Task[Inputs] = {
    val upstream = upstreamModules(m)
    Task.Anon {
      Inputs(
        worker = MavenResolverWorkerModule.worker(),
        environment = MavenResolverWorkerModule.environment(),
        root = description(m)(),
        modules = Task.traverse(upstream)(description)(),
        repositories = m.repositoriesTask(),
        mapDependencies = m.mapDependencies(),
        resolutionParams = m.resolutionParams(),
        resolutionCustomizer = m.resolutionCustomizer(),
        checkGradleModules = m.checkGradleModules(),
        artifactTypes = m.artifactTypes()
      )
    }
  }

  /**
   * The artifacts of `m`'s compile (`runtime = false`) or runtime classpath dependencies,
   * resolved by Maven Resolver; their source jars if `sources`.
   */
  def resolution(
      m: JavaModule,
      runtime: Boolean,
      sources: Boolean
  ): Task[Seq[MavenResolverSupport.ResolvedArtifact]] = {
    val in = inputs(m)
    Task.Anon {
      val i = in()
      val result = for {
        request <- request(i, runtime, sources, Task.log)
        artifacts <- call(i.worker.resolve(request, i.environment, workerLog(Task.log)))
        checked <- checkMapDependencies(artifacts, i.mapDependencies, sources)
      } yield checked
      result.get
    }
  }

  def classpath(m: JavaModule, runtime: Boolean, sources: Boolean): Task[Seq[PathRef]] = {
    val r = resolution(m, runtime, sources)
    Task.Anon(pathRefs(r()))
  }

  /** What `prepareOffline` fetches with this backend, besides the classpaths. */
  def prepareOffline(m: JavaModule, all: Boolean): Seq[Task[Seq[PathRef]]] =
    // The worker's own classpath comes from Coursier, the module dependencies (resolved by
    // resolvedMvnDeps/resolvedRunMvnDeps) go to the Maven local repository
    Seq(MavenResolverWorkerModule.workerClasspath) ++ (
      if (all) Seq(
        classpath(m, runtime = false, sources = true),
        classpath(m, runtime = true, sources = true)
      )
      else Nil
    )

  /**
   * `showMvnDepsTree` with this backend: the tree of the Maven resolution, as
   * `mvn dependency:tree` shows it (conflict losers removed; versions changed by
   * dependency management shown as `requested -> managed`). Like the Coursier tree
   * without flags it shows the compile scope; `--withCompile` adds the provided scope and
   * `--withRuntime` the runtime scope.
   */
  def depsTree(m: JavaModule, args: MvnDepsTreeArgs): Task[String] = {
    val in = inputs(m)
    Task.Anon {
      if (args.inverse.value || args.whatDependsOn.nonEmpty)
        Task.fail(
          "showMvnDepsTree --inverse and --whatDependsOn are not supported with " +
            "mill-resolver-backend: maven"
        )
      val i = in()
      val scopes = Set("compile") ++
        (if (args.withCompile.value) Set("provided", "system") else Set()) ++
        (if (args.withRuntime.value) Set("runtime") else Set())
      val result = for {
        request <- request(i, runtime = args.withRuntime.value, sources = false, Task.log)
        tree <- call(i.worker.tree(request, i.environment, workerLog(Task.log)))
      } yield renderTree(tree, scopes)
      result.get
    }
  }

  private def renderTree(roots: Seq[MavenResolverSupport.TreeNode], scopes: Set[String]): String = {
    val out = new StringBuilder
    def label(n: MavenResolverSupport.TreeNode) =
      if (n.module) n.artifactId
      else {
        val classifier = if (n.classifier.isEmpty) "" else s":${n.classifier}"
        val version =
          if (n.premanagedVersion.isEmpty || n.premanagedVersion == n.version) n.version
          else s"${n.premanagedVersion} -> ${n.version} (managed)"
        s"${n.groupId}:${n.artifactId}$classifier:$version"
      }
    def loop(nodes: Seq[MavenResolverSupport.TreeNode], prefix: String): Unit = {
      val shown = nodes.filter(n => scopes.contains(n.scope))
      for ((n, index) <- shown.zipWithIndex) {
        val last = index == shown.size - 1
        out ++= prefix ++ (if (last) "└─ " else "├─ ") ++ label(n) ++ "\n"
        loop(n.children, prefix + (if (last) "   " else "│  "))
      }
    }
    loop(roots, "")
    out.toString.stripSuffix("\n")
  }

  private def call[T](t: => T): Result[T] =
    try Result.Success(t)
    catch {
      case e: Exception =>
        Result.Failure(s"Dependency resolution with Maven Resolver failed: ${e.getMessage}")
    }

  private def request(
      i: Inputs,
      runtime: Boolean,
      sources: Boolean,
      log: Logger
  ): Result[MavenResolverSupport.Request] = {
    val unsupported = unsupportedParameters(i.resolutionParams, i.resolutionCustomizer)
    if (unsupported.nonEmpty)
      return Result.Failure(
        "The Maven Resolver backend cannot apply these resolution parameters of the " +
          s"module, which only Coursier supports: ${unsupported.mkString(", ")}"
      )
    if (i.resolutionParams.properties.nonEmpty)
      log.warn(
        "The Maven Resolver backend does not apply resolutionParams.properties (such as " +
          "the os.detected.* properties of OsDetectorModule): like mvn, it does not " +
          "interpolate the POMs of dependencies with them"
      )
    // KotlinModule sets checkGradleModules by default, so a warning would fire for every
    // Kotlin module on every resolution
    if (i.checkGradleModules)
      log.debug(
        "The Maven Resolver backend reads POMs only: checkGradleModules (Gradle module " +
          "metadata and its variants) does not apply"
      )
    val coursierOnly = (i.root +: i.modules).flatMap(m =>
      (m.dependencies.map(_._1) ++ m.managed).map(_.dep)
    ).filter { d =>
      val v = d.version
      v.endsWith("+") || v.startsWith("latest.")
    }
    if (coursierOnly.nonEmpty)
      return Result.Failure(
        "The Maven Resolver backend supports exact versions and Maven version ranges such as " +
          "[1.0,2.0), not Coursier's `1.+` or `latest.*`: " +
          coursierOnly.map(d => s"${d.module.repr}:${d.version}").distinct.mkString(", ")
      )
    // Dep#forceVersion() of the module resolved takes over the versions forced in
    // resolutionParams (as with Coursier); both apply to the whole graph
    val forced =
      (i.root.dependencies.collect {
        case (d, _) if d.force => dependency(i.mapDependencies(d.dep), "")
      } ++
        i.resolutionParams.forceVersion0.toSeq.map { case (m, v) =>
          MavenResolverSupport.Dependency(
            m.organization.value,
            m.name.value,
            v.asString,
            "",
            "",
            "",
            false,
            Nil
          )
        }).distinctBy(d => (d.groupId, d.artifactId))
    Result.Success(MavenResolverSupport.Request(
      root = module(i.root, i.mapDependencies, isRoot = true),
      modules = i.modules.map(module(_, i.mapDependencies, isRoot = false)),
      forced = forced,
      exclusions =
        i.resolutionParams.exclusions.toSeq.map((org, name) => (org.value, name.value)),
      repositories = mavenRepositories(i.repositories, log),
      classpath = if (runtime) "runtime" else "compile",
      artifactTypes = i.artifactTypes.map(_.value),
      sources = sources
    ))
  }

  /**
   * The parameters in `params` (or a customizer) that the Maven backend does not apply.
   * It applies forced versions and exclusions and warns about properties (see `resolve`);
   * Mill sets the default configuration per classpath (Maven scopes do that), and variant
   * attributes only matter for Gradle module metadata, which Maven Resolver does not read.
   */
  def unsupportedParameters(
      params: ResolutionParams,
      customizer: Option[coursier.Resolution => coursier.Resolution]
  ): Seq[String] = {
    val default = ResolutionParams()
    val normalized = params
      .withForceVersion0(Map.empty)
      .withProperties(Nil)
      .withExclusions(Set.empty)
      .withDefaultVariantAttributes(None)
      .withDefaultConfiguration(default.defaultConfiguration)
    val fields = (0 until normalized.productArity).collect {
      case i if normalized.productElement(i) != default.productElement(i) =>
        s"resolutionParams.${normalized.productElementName(i)}"
    }
    fields ++ customizer.map(_ => "resolutionCustomizer")
  }

  /**
   * Coursier applies `mapDependencies` to every dependency of the graph, the Maven backend
   * to the dependencies the modules declare. Fails if the mapping would change a
   * resolved artifact, rather than return a classpath that ignores it.
   */
  private def checkMapDependencies(
      artifacts: Seq[MavenResolverSupport.ResolvedArtifact],
      mapDependencies: Dependency => Dependency,
      sources: Boolean
  ): Result[Seq[MavenResolverSupport.ResolvedArtifact]] = {
    val changed =
      if (sources) Nil
      else artifacts.flatMap { a =>
        val dep = Dependency(
          coursier.Module(coursier.Organization(a.groupId), coursier.ModuleName(a.artifactId)),
          a.version
        )
        val mapped = mapDependencies(dep)
        Option.when(mapped.module != dep.module || mapped.version != dep.version)(
          s"${a.groupId}:${a.artifactId}:${a.version} -> " +
            s"${mapped.module.organization.value}:${mapped.module.name.value}:${mapped.version}"
        )
      }
    if (changed.isEmpty) Result.Success(artifacts)
    else Result.Failure(
      "mapDependencies changes transitive dependencies, which the Maven Resolver backend " +
        "does not apply it to (only to the dependencies the modules declare): " +
        changed.mkString(", ") + ". Declare these dependencies, or use depManagement or " +
        "forceVersion instead."
    )
  }

  /**
   * A module for the worker. Forced versions (`Dep#forceVersion`) of an upstream module are
   * its first dependency management entries; `mapDependencies` (of the module being
   * resolved) applies to the declarations of all modules.
   */
  def module(
      m: ModuleDescription,
      mapDependencies: Dependency => Dependency,
      isRoot: Boolean
  ): MavenResolverSupport.Module = {
    // The root's forced versions apply to the whole graph (see `resolve`)
    val forced = if (isRoot) Nil else m.dependencies.collect { case (d, _) if d.force => d }
    MavenResolverSupport.Module(
      groupId = m.id.organization.value,
      artifactId = m.id.name.value,
      version = JavaModule.internalVersion,
      // Module dependencies first (for a test module: the tested module's dependencies
      // before its own, as on mvn's test classpath). The order is the classpath order and
      // decides between equally near versions
      dependencies =
        m.moduleDependencies.map { case (id, scope) =>
          MavenResolverSupport.Dependency(
            groupId = id.organization.value,
            artifactId = id.name.value,
            version = JavaModule.internalVersion,
            classifier = "",
            `type` = "",
            scope = scope,
            optional = false,
            exclusions = Nil
          )
        } ++
          m.dependencies.map { case (d, scope) => dependency(mapDependencies(d.dep), scope) },
      managed = (forced ++ m.managed).map(d => dependency(mapDependencies(d.dep), "")),
      boms = m.boms.map(bom),
      bomModules = m.bomModules.map(id => s"${id.organization.value}:${id.name.value}")
    )
  }

  def pathRefs(artifacts: Seq[MavenResolverSupport.ResolvedArtifact]): Seq[PathRef] =
    BuildCtx.withFilesystemCheckerDisabled {
      artifacts.map(a => PathRef(os.Path(a.path), quick = true).withRevalidateOnce)
    }

  def workerLog(log: Logger): MavenResolverSupport.Log = new MavenResolverSupport.Log {
    def debug(msg: String): Unit = log.debug(msg)
    def warn(msg: String): Unit = log.warn(msg)
    def ticker(msg: String): Unit = log.ticker(msg)
  }

  def dependency(d: Dependency, scope: String): MavenResolverSupport.Dependency =
    MavenResolverSupport.Dependency(
      groupId = d.module.organization.value,
      artifactId = d.module.name.value,
      version = d.version,
      classifier = d.publication.classifier.value,
      `type` = d.publication.`type`.value,
      scope = scope,
      optional = d.optional,
      exclusions = d.minimizedExclusions.toSeq().map((org, name) => (org.value, name.value))
    )

  def bom(b: BomDependency): MavenResolverSupport.Bom =
    MavenResolverSupport.Bom(
      groupId = b.module.organization.value,
      artifactId = b.module.name.value,
      version = b.version
    )

  /**
   * The Maven repositories among `repositories`. Maven Resolver reads Maven-layout
   * repositories only; the others (such as `ivy2Local`) are skipped, which is reported at
   * debug level.
   */
  def mavenRepositories(
      repositories: Seq[Repository],
      log: Logger
  ): Seq[MavenResolverSupport.Repository] = {
    val (maven, other) = repositories.partitionMap {
      case m: MavenRepository => Left(m)
      case r => Right(r)
    }
    if (other.nonEmpty)
      log.debug(
        s"Maven Resolver backend: skipping ${other.size} repositories without Maven layout: " +
          other.map(_.getClass.getSimpleName).mkString(", ")
      )
    maven.map { m =>
      // Coursier sends credentials marked httpsOnly (its default) over https only
      val credentials = m.authentication.filter(a => !a.httpsOnly || m.root.startsWith("https://"))
      if (credentials.isEmpty && m.authentication.nonEmpty)
        log.debug(s"Maven Resolver backend: not sending the https-only credentials to ${m.root}")
      MavenResolverSupport.Repository(
        m.root,
        credentials.map(a => MavenResolverSupport.Credentials(a.user, a.passwordOpt, a.httpHeaders))
      )
    }
  }
}
