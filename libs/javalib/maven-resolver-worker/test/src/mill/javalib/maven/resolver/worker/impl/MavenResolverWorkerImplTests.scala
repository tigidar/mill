package mill.javalib.maven.resolver.worker.impl

import mill.javalib.internal.MavenResolverSupport.*
import mill.javalib.maven.resolver.worker.impl.TestRepo.{Dep, Module as RepoModule}
import utest.*

/**
 * Resolution behaviour of the worker against Maven-layout repositories in local
 * directories (no network, no `~/.m2`).
 */
object MavenResolverWorkerImplTests extends TestSuite {

  object NoLog extends Log {
    def debug(msg: String): Unit = ()
    def warn(msg: String): Unit = ()
    def ticker(msg: String): Unit = ()
  }

  /** A worker with an empty settings.xml and its own local repository. */
  def withWorker[A](settings: String = "<settings/>")(f: MavenResolverWorkerImpl => A): A = {
    val dir = os.temp.dir(prefix = "maven-worker-test")
    os.write(dir / "settings.xml", settings)
    val worker = MavenResolverWorkerImpl(SessionConfig(
      localRepositoryPath = (dir / "local").toString,
      userSettingsPath = Some((dir / "settings.xml").toString),
      globalSettingsPath = None,
      offline = false,
      environment = Map.empty
    ))
    try f(worker)
    finally {
      worker.close()
      os.remove.all(dir)
    }
  }

  def dep(
      coords: String,
      exclusions: Seq[(String, String)] = Nil,
      scope: String = "",
      optional: Boolean = false,
      tpe: String = "",
      classifier: String = ""
  ): Dependency = {
    val parts = coords.split(":", -1)
    Dependency(
      parts(0),
      parts(1),
      parts.lift(2).getOrElse(""),
      classifier,
      tpe,
      scope,
      optional,
      exclusions
    )
  }

  def repo(root: os.Path): Repository = Repository(root.toNIO.toUri.toString)

  def module(
      coords: String,
      deps: Seq[Dependency] = Nil,
      managed: Seq[Dependency] = Nil,
      boms: Seq[Bom] = Nil,
      bomModules: Seq[String] = Nil
  ): Module = {
    val Array(g, a, v) = coords.split(":")
    Module(g, a, v, deps, managed, boms, bomModules)
  }

  def request(
      deps: Seq[Dependency],
      repos: Seq[Repository],
      managed: Seq[Dependency] = Nil,
      boms: Seq[Bom] = Nil,
      sources: Boolean = false,
      classpath: String = "compile",
      modules: Seq[Module] = Nil,
      artifactTypes: Set[String] = Set("jar", "bundle", "test-jar"),
      forced: Seq[Dependency] = Nil,
      exclusions: Seq[(String, String)] = Nil
  ): Request = Request(
    root = module("mill-internal:root:0+mill-internal", deps, managed, boms),
    modules = modules,
    forced = forced,
    exclusions = exclusions,
    repositories = repos,
    classpath = classpath,
    artifactTypes = artifactTypes,
    sources = sources
  )

  def names(artifacts: Seq[ResolvedArtifact]): Seq[String] =
    artifacts.map(a => os.Path(a.path).last)

  /**
   * lib-a 1.0 -> lib-b 1.0 -> lib-c 1.0; lib-c 2.0; a BOM managing lib-b and lib-c to 2.0;
   * sources only for lib-a.
   */
  def basicRepo(): os.Path = TestRepo.write(
    os.temp.dir(prefix = "maven-test-repo"),
    RepoModule(
      "org.example:lib-a:1.0",
      deps = Seq(Dep("org.example:lib-b:1.0")),
      classifiers = Seq("sources")
    ),
    RepoModule("org.example:lib-b:1.0", deps = Seq(Dep("org.example:lib-c:1.0"))),
    RepoModule("org.example:lib-b:2.0", deps = Seq(Dep("org.example:lib-c:2.0"))),
    RepoModule("org.example:lib-c:1.0"),
    RepoModule("org.example:lib-c:2.0"),
    RepoModule(
      "org.example:bom:1.0",
      packaging = "pom",
      managed = Seq(Dep("org.example:lib-b:2.0"), Dep("org.example:lib-c:2.0"))
    )
  )

  val tests: Tests = Tests {
    test("transitive") {
      val r = basicRepo()
      withWorker() { worker =>
        val result = worker.resolve(request(Seq(dep("org.example:lib-a:1.0")), Seq(repo(r))), NoLog)
        assert(names(result) == Seq("lib-a-1.0.jar", "lib-b-1.0.jar", "lib-c-1.0.jar"))
        val a = result.head
        assert(a.groupId == "org.example", a.artifactId == "lib-a", a.version == "1.0")
        assert(a.extension == "jar", a.classifier == "")
      }
    }

    test("classpathScopes") {
      // impl -> api (compile), core (runtime), tool (provided), check (test): the
      // log4j-slf4j2-impl -> log4j-core case. `mvn` puts core on the runtime classpath
      // only, and never the provided/test dependencies of a dependency.
      val r = TestRepo.write(
        os.temp.dir(prefix = "maven-test-repo"),
        RepoModule(
          "org.example:impl:1.0",
          deps = Seq(
            Dep("org.example:api:1.0"),
            Dep("org.example:core:1.0", scope = "runtime"),
            Dep("org.example:tool:1.0", scope = "provided"),
            Dep("org.example:check:1.0", scope = "test")
          )
        ),
        RepoModule("org.example:api:1.0"),
        RepoModule("org.example:core:1.0", deps = Seq(Dep("org.example:core-dep:1.0"))),
        RepoModule("org.example:core-dep:1.0"),
        RepoModule("org.example:tool:1.0"),
        RepoModule("org.example:check:1.0")
      )
      withWorker() { worker =>
        def resolve(classpath: String) = names(worker.resolve(
          request(Seq(dep("org.example:impl:1.0")), Seq(repo(r)), classpath = classpath),
          NoLog
        ))
        assert(resolve("compile") == Seq("impl-1.0.jar", "api-1.0.jar"))
        assert(
          resolve("runtime") ==
            Seq("impl-1.0.jar", "api-1.0.jar", "core-1.0.jar", "core-dep-1.0.jar")
        )
      }
    }

    test("modulesLikeAReactor") {
      // root -> module a (compile) -> lib-a (compile), core (runtime), tool (provided),
      // opt (optional); root -> module p (provided) -> api (compile)
      val r = TestRepo.write(
        os.temp.dir(prefix = "maven-test-repo"),
        RepoModule("org.example:lib-a:1.0"),
        RepoModule("org.example:core:1.0"),
        RepoModule("org.example:tool:1.0"),
        RepoModule("org.example:opt:1.0"),
        RepoModule("org.example:api:1.0")
      )
      val a = module(
        "mill-internal:a:0+mill-internal",
        deps = Seq(
          dep("org.example:lib-a:1.0"),
          dep("org.example:core:1.0", scope = "runtime"),
          dep("org.example:tool:1.0", scope = "provided"),
          dep("org.example:opt:1.0", optional = true)
        )
      )
      val p = module("mill-internal:p:0+mill-internal", deps = Seq(dep("org.example:api:1.0")))
      withWorker() { worker =>
        def resolve(classpath: String) = names(worker.resolve(
          request(
            Seq(
              dep("mill-internal:a:0+mill-internal"),
              dep("mill-internal:p:0+mill-internal", scope = "provided")
            ),
            Seq(repo(r)),
            modules = Seq(a, p),
            classpath = classpath
          ),
          NoLog
        ))
        assert(resolve("compile") == Seq("lib-a-1.0.jar", "api-1.0.jar"))
        assert(resolve("runtime") == Seq("lib-a-1.0.jar", "core-1.0.jar"))
      }
    }

    test("bomModulesAndManagedExclusions") {
      val r = basicRepo()
      // the BOM module manages lib-c; the root's own depManagement excludes lib-c from
      // lib-b, also for the direct dependency on lib-b (as Maven's model builder does)
      val bomModule =
        module("mill-internal:bom:0+mill-internal", managed = Seq(dep("org.example:lib-c:2.0")))
      withWorker() { worker =>
        val viaBomModule = worker.resolve(
          Request(
            module(
              "mill-internal:root:0+mill-internal",
              deps = Seq(dep("org.example:lib-a:1.0")),
              bomModules = Seq("mill-internal:bom")
            ),
            Seq(bomModule),
            Nil,
            Nil,
            Seq(repo(r)),
            "compile",
            Set("jar"),
            sources = false
          ),
          NoLog
        )
        assert(names(viaBomModule) == Seq("lib-a-1.0.jar", "lib-b-1.0.jar", "lib-c-2.0.jar"))
        val excluded = worker.resolve(
          request(
            Seq(dep("org.example:lib-b:1.0")),
            Seq(repo(r)),
            managed = Seq(dep("org.example:lib-b", exclusions = Seq("org.example" -> "lib-c")))
          ),
          NoLog
        )
        assert(names(excluded) == Seq("lib-b-1.0.jar"))
      }
    }

    test("typesAndArtifactTypes") {
      // `test-jar` is the `tests` classifier of the jar; a `pom` dependency contributes
      // its dependencies but no file to the classpath
      val r = TestRepo.write(
        os.temp.dir(prefix = "maven-test-repo"),
        RepoModule("org.example:testlib:1.0", classifiers = Seq("tests")),
        RepoModule(
          "org.example:aggregate:1.0",
          packaging = "pom",
          deps = Seq(Dep("org.example:lib:1.0"))
        ),
        RepoModule("org.example:lib:1.0")
      )
      withWorker() { worker =>
        val result = worker.resolve(
          request(
            Seq(
              dep("org.example:testlib:1.0", tpe = "test-jar"),
              dep("org.example:aggregate:1.0", tpe = "pom")
            ),
            Seq(repo(r))
          ),
          NoLog
        )
        assert(names(result) == Seq("testlib-1.0-tests.jar", "lib-1.0.jar"))
      }
    }

    test("moduleChangesAreSeenByTheSameWorker") {
      val r = basicRepo()
      withWorker() { worker =>
        def resolve(moduleDep: String) = names(worker.resolve(
          request(
            Seq(dep("mill-internal:a:0+mill-internal")),
            Seq(repo(r)),
            modules = Seq(module("mill-internal:a:0+mill-internal", deps = Seq(dep(moduleDep))))
          ),
          NoLog
        ))
        assert(resolve("org.example:lib-c:1.0") == Seq("lib-c-1.0.jar"))
        assert(resolve("org.example:lib-c:2.0") == Seq("lib-c-2.0.jar"))
      }
    }

    test("forcedVersionsApplyToTheWholeGraph") {
      // root -> lib-a -> lib-b -> lib-c 1.0, root -> lib-c 1.0, root -> module a -> lib-c 1.0
      val r = basicRepo()
      withWorker() { worker =>
        val result = worker.resolve(
          request(
            Seq(
              dep("org.example:lib-a:1.0"),
              dep("org.example:lib-c:1.0"),
              dep("mill-internal:a:0+mill-internal")
            ),
            Seq(repo(r)),
            modules = Seq(
              module("mill-internal:a:0+mill-internal", deps = Seq(dep("org.example:lib-b:1.0")))
            ),
            managed = Seq(dep("org.example:lib-b:2.0")),
            forced = Seq(dep("org.example:lib-c:2.0"), dep("org.example:lib-b:1.0"))
          ),
          NoLog
        )
        // forced versions win over declared and managed ones
        assert(names(result).toSet == Set("lib-a-1.0.jar", "lib-b-1.0.jar", "lib-c-2.0.jar"))
      }
    }

    test("globalExclusions") {
      val r = basicRepo()
      withWorker() { worker =>
        val excluded = worker.resolve(
          request(
            Seq(dep("org.example:lib-a:1.0"), dep("org.example:lib-c:1.0")),
            Seq(repo(r)),
            exclusions = Seq("org.example" -> "lib-c")
          ),
          NoLog
        )
        assert(names(excluded) == Seq("lib-a-1.0.jar", "lib-b-1.0.jar"))
      }
    }

    test("treeAfterConflictResolution") {
      // root -> lib-a -> lib-b -> lib-c 1.0 and root -> lib-c 2.0: nearest wins, the loser
      // is not in the tree; lib-b is managed to 2.0 (and then needs lib-c 2.0)
      val r = basicRepo()
      withWorker() { worker =>
        val req = request(
          Seq(dep("org.example:lib-a:1.0"), dep("org.example:lib-c:2.0")),
          Seq(repo(r)),
          managed = Seq(dep("org.example:lib-b:2.0"))
        )
        // one version of each artifact on the classpath
        val classpath = names(worker.resolve(req, NoLog))
        assert(classpath == Seq("lib-a-1.0.jar", "lib-b-2.0.jar", "lib-c-2.0.jar"))
        val tree = worker.tree(req, NoLog)
        def show(nodes: Seq[TreeNode]): Seq[String] = nodes.map(n =>
          s"${n.artifactId}:${n.premanagedVersion}->${n.version}(${n.scope})" +
            show(n.children).mkString("[", ",", "]")
        )
        assert(show(tree) == Seq(
          "lib-a:->1.0(compile)[lib-b:1.0->2.0(compile)[]]",
          "lib-c:->2.0(compile)[]"
        ))
      }
    }

    test("classpathOrderIsMavens") {
      // depth-first pre-order of the tree, like `mvn dependency:build-classpath`
      val r = TestRepo.write(basicRepo(), RepoModule("org.example:other:1.0"))
      withWorker() { worker =>
        val result = worker.resolve(
          request(Seq(dep("org.example:lib-a:1.0"), dep("org.example:other:1.0")), Seq(repo(r))),
          NoLog
        )
        assert(names(result) == Seq(
          "lib-a-1.0.jar",
          "lib-b-1.0.jar",
          "lib-c-1.0.jar",
          "other-1.0.jar"
        ))
      }
    }

    test("bomManagesTransitiveAndVersionlessDeps") {
      val r = basicRepo()
      withWorker() { worker =>
        val result = worker.resolve(
          request(
            Seq(dep("org.example:lib-a:1.0"), dep("org.example:lib-c")),
            Seq(repo(r)),
            boms = Seq(Bom("org.example", "bom", "1.0"))
          ),
          NoLog
        )
        assert(names(result).toSet == Set("lib-a-1.0.jar", "lib-b-2.0.jar", "lib-c-2.0.jar"))
      }
    }

    test("managedVersionsOverrideTransitiveVersions") {
      val r = basicRepo()
      withWorker() { worker =>
        val result = worker.resolve(
          request(
            Seq(dep("org.example:lib-a:1.0")),
            Seq(repo(r)),
            managed = Seq(dep("org.example:lib-c:2.0"))
          ),
          NoLog
        )
        assert(names(result) == Seq("lib-a-1.0.jar", "lib-b-1.0.jar", "lib-c-2.0.jar"))
      }
    }

    test("versionlessDepWithoutManagementFails") {
      val r = basicRepo()
      withWorker() { worker =>
        val result =
          scala.util.Try(worker.resolve(
            request(Seq(dep("org.example:lib-c")), Seq(repo(r))),
            NoLog
          ))
        assert(result.failed.get.getMessage.contains("No version for org.example:lib-c"))
      }
    }

    test("exclusions") {
      val r = basicRepo()
      withWorker() { worker =>
        val result = worker.resolve(
          request(
            Seq(dep("org.example:lib-a:1.0", exclusions = Seq("org.example" -> "lib-c"))),
            Seq(repo(r))
          ),
          NoLog
        )
        assert(names(result) == Seq("lib-a-1.0.jar", "lib-b-1.0.jar"))
      }
    }

    test("sourcesSkipArtifactsWithoutSourceJar") {
      val r = basicRepo()
      withWorker() { worker =>
        val result = worker.resolve(
          request(Seq(dep("org.example:lib-a:1.0")), Seq(repo(r)), sources = true),
          NoLog
        )
        assert(names(result) == Seq("lib-a-1.0-sources.jar"))
        assert(result.head.classifier == "sources")
      }
    }

    test("repositoriesWithTheSameUrlPrefixAreAllUsed") {
      // Two repositories whose URLs share a long prefix; the artifact is only in the
      // second one. With ids truncated from the URL, Maven Resolver dropped the second.
      val parent =
        os.temp.dir(prefix = "maven-test-repos") / "commonprefix-commonprefix-commonprefix"
      os.makeDir.all(parent / "one")
      val two = TestRepo.write(parent / "two", RepoModule("org.example:demo:1.0"))
      withWorker() { worker =>
        val result = worker.resolve(
          request(Seq(dep("org.example:demo:1.0")), Seq(repo(parent / "one"), repo(two))),
          NoLog
        )
        assert(names(result) == Seq("demo-1.0.jar"))
      }
    }

    test("missingArtifactFails") {
      val r = basicRepo()
      withWorker() { worker =>
        val result = scala.util.Try(
          worker.resolve(request(Seq(dep("org.example:no-such:9.9")), Seq(repo(r))), NoLog)
        )
        assert(result.failed.get.getMessage.contains("org.example:no-such:jar:9.9"))
      }
    }

    test("failureMessageCarriesRootCause") {
      // Port 1 on loopback: the connection is refused. The top-level Maven Resolver
      // message only names the artifact; the cause must reach the task failure.
      withWorker() { worker =>
        val unreachable = Repository("http://127.0.0.1:1/maven2")
        val result = scala.util.Try(
          worker.resolve(request(Seq(dep("org.example:lib-a:1.0")), Seq(unreachable)), NoLog)
        )
        val msg = result.failed.get.getMessage
        assert(msg.contains("caused by:"))
        assert(msg.contains("127.0.0.1:1"))
      }
    }

    test("describeJoinsDistinctCauses") {
      val root = java.net.UnknownHostException("repo1.maven.org")
      // Maven Resolver appends the cause's message to its own, as here
      val mid =
        RuntimeException("Could not transfer artifact x from/to central: repo1.maven.org", root)
      val top = RuntimeException("Failed to collect dependencies at x", mid)
      val expected = Seq(
        "Failed to collect dependencies at x",
        "Could not transfer artifact x from/to central: repo1.maven.org",
        "java.net.UnknownHostException: repo1.maven.org"
      ).mkString(": caused by: ")
      assert(MavenResolverWorkerImpl.describe(top) == expected)
      val wrapped = RuntimeException(root.toString, root)
      assert(MavenResolverWorkerImpl.describe(wrapped) == root.toString)
      assert(MavenResolverWorkerImpl.describe(RuntimeException()) == "java.lang.RuntimeException")
    }

    test("concurrentResolutions") {
      // One worker serves all modules of a build, also when Mill resolves them in parallel
      val r = basicRepo()
      withWorker() { worker =>
        val futures = (1 to 8).map { i =>
          val deps =
            if (i % 2 == 0) Seq(dep("org.example:lib-a:1.0")) else Seq(dep("org.example:lib-b:2.0"))
          java.util.concurrent.CompletableFuture.supplyAsync(() =>
            names(worker.resolve(request(deps, Seq(repo(r))), NoLog))
          )
        }
        val results = futures.map(_.get())
        for ((res, i) <- results.zipWithIndex) {
          val expected =
            if ((i + 1) % 2 == 0) Seq("lib-a-1.0.jar", "lib-b-1.0.jar", "lib-c-1.0.jar")
            else Seq("lib-b-2.0.jar", "lib-c-2.0.jar")
          assert(res == expected)
        }
      }
    }
  }
}
