package mill
package javalib

import mill.api.{Discover, ResolverType}
import mill.javalib.MavenTestRepo.{Dep as D, Module as M}
import mill.javalib.publish.{License, PomSettings, VersionControl}
import mill.testkit.{TestRootModule, UnitTester}
import utest.*

/**
 * Module-level behaviour of the Maven resolver backend (`mill-resolver-backend: maven`),
 * compared against what the Coursier backend resolves for the same modules. Both backends
 * resolve from a Maven repository in a local directory; the Maven backend gets its own
 * local repository and an empty settings.xml (no network, no `~/.m2`).
 */
object MavenResolverBackendTests extends TestSuite {

  val repoDir: os.Path = MavenTestRepo.write(
    os.temp.dir(prefix = "maven-backend-repo"),
    M(
      "org.example:lib-a:1.0",
      deps = Seq(D("org.example:lib-b:1.0")),
      classifiers = Seq("sources")
    ),
    M("org.example:lib-b:1.0", deps = Seq(D("org.example:lib-c:1.0"))),
    M("org.example:lib-b:2.0", deps = Seq(D("org.example:lib-c:2.0"))),
    M("org.example:lib-c:1.0"),
    M("org.example:lib-c:2.0"),
    M("org.example:lib-c:3.0"),
    M("org.example:gson:1.0"),
    // log4j-slf4j2-impl -> log4j-api (compile), log4j-core (runtime)
    M(
      "org.example:impl:1.0",
      deps = Seq(D("org.example:api:1.0"), D("org.example:core:1.0", scope = "runtime"))
    ),
    M("org.example:api:1.0"),
    M("org.example:testlib:1.0", classifiers = Seq("tests")),
    M("org.example:props:1.0", deps = Seq(D("org.example:lib-c:${lib.version}"))),
    M("org.example:core:1.0"),
    M(
      "org.example:bom:1.0",
      packaging = "pom",
      managed = Seq(D("org.example:lib-b:2.0"), D("org.example:lib-c:2.0"))
    )
  )
  val repoUri: String = repoDir.toNIO.toUri.toString

  // Two repositories whose URLs share their first 40 characters (and more), the artifact
  // only in the second
  val samePrefixRepos: Seq[String] = {
    val parent = os.temp.dir(prefix = "maven-backend-repos") / "commonprefix1234"
    os.makeDir.all(parent / "one")
    MavenTestRepo.write(parent / "two", M("org.example:demo:1.0"))
    Seq(parent / "one", parent / "two").map(_.toNIO.toUri.toString)
  }

  /**
   * Points the Maven backend's session at its own local repository and an empty
   * settings.xml (it reads them from daemon system properties).
   */
  def withIsolatedMaven[T](f: => T): T = withIsolatedMaven("<settings/>")(f)

  def withIsolatedMaven[T](settings: String)(f: => T): T = {
    val dir = os.temp.dir(prefix = "maven-backend-test")
    os.write(dir / "settings.xml", settings)
    val props = Seq(
      "maven.repo.local" -> (dir / "local").toString,
      "maven.user.settings" -> (dir / "settings.xml").toString
    )
    val previous = props.map { case (k, _) => k -> sys.props.get(k) }
    props.foreach { case (k, v) => sys.props(k) = v }
    try f
    finally {
      previous.foreach {
        case (k, Some(v)) => sys.props(k) = v
        case (k, None) => sys.props.remove(k)
      }
      os.remove.all(dir)
    }
  }

  trait Backend extends JavaModule {
    def backend: ResolverType
    override private[mill] def resolverBackend: ResolverType = backend
    override def repositoriesTask = Task.Anon(Seq(coursier.maven.MavenRepository(repoUri)))
  }

  abstract class Build(selected: ResolverType) extends TestRootModule {
    trait B extends Backend { def backend = selected }

    object a extends B {
      def mvnDeps = Seq(mvn"org.example:gson:1.0")
    }
    object b extends B {
      def moduleDeps = Seq(a)
      object test extends JavaTests, B {
        def testFramework = "none"
        def mvnDeps = Seq(mvn"org.example:lib-c:3.0")
      }
    }
    object opt extends B {
      def mvnDeps = Seq(mvn"org.example:gson:1.0".optional())
      object downstream extends B { def moduleDeps = Seq(opt) }
    }
    object cmd extends B { def compileModuleDeps = Seq(a) }
    object rmd extends B { def runModuleDeps = Seq(a) }
    object bom extends B {
      def bomMvnDeps = Seq(mvn"org.example:bom:1.0")
      def mvnDeps = Seq(mvn"org.example:lib-a:1.0", mvn"org.example:lib-c")
    }
    object dm extends B {
      def depManagement = Seq(mvn"org.example:lib-c:2.0")
      def mvnDeps = Seq(mvn"org.example:lib-a:1.0")
    }
    object forced extends B {
      def mvnDeps = Seq(
        mvn"org.example:lib-a:1.0",
        mvn"org.example:lib-c:3.0".forceVersion()
      )
    }
    object excl extends B {
      def mvnDeps = Seq(mvn"org.example:lib-a:1.0".exclude("org.example" -> "lib-c"))
    }
    object bomMod extends B with BomModule {
      def depManagement = Seq(mvn"org.example:lib-c:2.0")
    }
    object usesBomMod extends B {
      def bomModuleDeps = Seq(bomMod)
      def mvnDeps = Seq(mvn"org.example:lib-a:1.0")
    }
    object dmExcl extends B {
      def depManagement = Seq(mvn"org.example:lib-b:1.0".exclude("org.example" -> "lib-c"))
      def mvnDeps = Seq(mvn"org.example:lib-a:1.0")
    }
    object testJar extends B {
      def mvnDeps = Seq(mvn"org.example:testlib:1.0;type=test-jar")
    }
    // depManagement of an upstream module: for its own dependencies (u1), not for the
    // dependencies of the modules depending on it (u2)
    object up extends B {
      def depManagement = Seq(mvn"org.example:lib-c:2.0")
      def mvnDeps = Seq(mvn"org.example:lib-a:1.0")
    }
    object u1 extends B { def moduleDeps = Seq(up) }
    object upDmOnly extends B { def depManagement = Seq(mvn"org.example:lib-c:2.0") }
    object u2 extends B {
      def moduleDeps = Seq(upDmOnly)
      def mvnDeps = Seq(mvn"org.example:lib-b:1.0")
    }
    // resolutionParams
    trait Params extends B {
      def params: coursier.params.ResolutionParams => coursier.params.ResolutionParams
      override def resolutionParams = Task.Anon(params(super.resolutionParams()))
    }
    object forcedParams extends Params {
      // as ScalaModule forces scala-library & co. to scalaVersion
      def params = _.addForceVersion0(
        coursier.Module(coursier.Organization("org.example"), coursier.ModuleName("lib-c")) ->
          coursier.version.VersionConstraint("2.0")
      )
      def moduleDeps = Seq(up)
      def mvnDeps = Seq(mvn"org.example:lib-b:1.0", mvn"org.example:lib-c:1.0")
    }
    object properties extends Params {
      // as OsDetectorModule sets os.detected.* for POM interpolation
      def params = _.addProperties("lib.version" -> "2.0")
      def mvnDeps = Seq(mvn"org.example:props:1.0")
    }
    object exclusions extends Params {
      def params = _.withExclusions(
        Set((coursier.Organization("org.example"), coursier.ModuleName("lib-c")))
      )
      def mvnDeps = Seq(mvn"org.example:lib-a:1.0")
    }
    object profiles extends Params {
      def params = _.withProfiles(Set("p"))
      def mvnDeps = Seq(mvn"org.example:lib-a:1.0")
    }
    object customized extends B {
      override def resolutionCustomizer = Task.Anon(Some((r: coursier.Resolution) => r))
      def mvnDeps = Seq(mvn"org.example:lib-a:1.0")
    }
    object coursierVersionSyntax extends B {
      def mvnDeps = Seq(mvn"org.example:lib-c:1.+")
    }
    object mapped extends B {
      override def mapDependencies = Task.Anon { (d: coursier.Dependency) =>
        if (d.module.name.value == "lib-c") d.withVersion("2.0") else d
      }
      def mvnDeps = Seq(mvn"org.example:lib-a:1.0")
    }
    object conflict extends B {
      // lib-a -> lib-b -> lib-c 1.0 and a direct lib-c 2.0, lib-b managed to 2.0
      def depManagement = Seq(mvn"org.example:lib-b:2.0")
      def mvnDeps = Seq(mvn"org.example:lib-a:1.0", mvn"org.example:lib-c:2.0")
      def moduleDeps = Seq(scoped)
    }
    object withCredentials extends B {
      override def repositoriesTask = Task.Anon(Seq(coursier.maven.MavenRepository(
        repoUri,
        authentication = Some(coursier.core.Authentication("build-user", "BuildSecret1"))
      )))
      def mvnDeps = Seq(mvn"org.example:lib-a:1.0")
    }
    object twoRepos extends B {
      override def repositoriesTask =
        Task.Anon(samePrefixRepos.map(coursier.maven.MavenRepository(_)))
      def mvnDeps = Seq(mvn"org.example:demo:1.0")
    }
    object scoped extends B {
      def mvnDeps = Seq(mvn"org.example:impl:1.0")
    }
    object pub extends B with PublishModule {
      def mvnDeps = Seq(mvn"org.example:lib-a:1.0")
      def publishVersion = "0.1.0"
      def pomSettings = PomSettings(
        "d",
        "org.example",
        "https://example.org",
        Seq(License.MIT),
        VersionControl.github("a", "b"),
        Seq()
      )
    }
  }

  object CoursierBuild extends Build(ResolverType.Coursier) {
    lazy val millDiscover = Discover[this.type]
  }
  object MavenBuild extends Build(ResolverType.Maven) {
    lazy val millDiscover = Discover[this.type]
  }

  def eval[T](build: Build, task: Build => Task[T]): T = withIsolatedMaven {
    UnitTester(build, null).scoped { tester =>
      tester(task(build)) match {
        case Right(result) => result.value
        case Left(failure) => throw new Exception(s"${task(build)} failed: $failure")
      }
    }
  }

  def names(paths: Seq[PathRef]): Seq[String] =
    // the jars only, not the class directories of modules
    paths.map(_.path).filter(_.ext == "jar").map(_.last)

  def tests: Tests = Tests {
    def check(
        task: Build => Task[Seq[PathRef]],
        expected: Seq[String],
        absent: Seq[String] = Nil
    ) = {
      val viaCoursier = names(eval(CoursierBuild, task))
      val viaMaven = names(eval(MavenBuild, task))
      for (jar <- expected) {
        assert(viaCoursier.contains(jar))
        assert(viaMaven.contains(jar))
      }
      for (jar <- absent) {
        assert(!viaCoursier.contains(jar))
        assert(!viaMaven.contains(jar))
      }
      (viaCoursier, viaMaven)
    }

    test("moduleDepsCompile") - check(_.b.compileClasspath, Seq("gson-1.0.jar"))
    test("moduleDepsRun") - check(_.b.runClasspath, Seq("gson-1.0.jar"))
    test("moduleDepsFirst") {
      // Maven backend: the dependencies of moduleDeps before the module's own (for a test
      // module: the tested module's dependencies first, as on mvn's test classpath);
      // Coursier orders differently
      val (viaCoursier, viaMaven) = check(_.b.test.resolvedRunMvnDeps, Nil)
      assert(viaMaven == Seq("gson-1.0.jar", "lib-c-3.0.jar"))
      assert(viaCoursier == Seq("lib-c-3.0.jar", "gson-1.0.jar"))
    }
    test("testModuleRun") - check(_.b.test.runClasspath, Seq("gson-1.0.jar", "lib-c-3.0.jar"))
    test("optionalNotTransitive") {
      check(_.opt.compileClasspath, Seq("gson-1.0.jar"))
      check(_.opt.downstream.compileClasspath, Nil, absent = Seq("gson-1.0.jar"))
    }
    test("compileModuleDeps") {
      check(_.cmd.compileClasspath, Seq("gson-1.0.jar"))
      check(_.cmd.runClasspath, Nil, absent = Seq("gson-1.0.jar"))
    }
    test("runModuleDeps") {
      check(_.rmd.runClasspath, Seq("gson-1.0.jar"))
      check(_.rmd.compileClasspath, Nil, absent = Seq("gson-1.0.jar"))
    }
    test("bom") - check(
      _.bom.compileClasspath,
      Seq("lib-a-1.0.jar", "lib-b-2.0.jar", "lib-c-2.0.jar"),
      absent = Seq("lib-b-1.0.jar", "lib-c-1.0.jar")
    )
    test("depManagement") - check(
      _.dm.compileClasspath,
      Seq("lib-a-1.0.jar", "lib-b-1.0.jar", "lib-c-2.0.jar"),
      absent = Seq("lib-c-1.0.jar")
    )
    test("forceVersion") - check(
      _.forced.compileClasspath,
      Seq("lib-c-3.0.jar"),
      absent = Seq("lib-c-1.0.jar")
    )
    test("exclusion") - check(
      _.excl.compileClasspath,
      Seq("lib-a-1.0.jar", "lib-b-1.0.jar"),
      absent = Seq("lib-c-1.0.jar")
    )

    // runtime-scope transitive dependencies are on the run classpath only
    test("runtimeScopeTransitive") {
      check(
        _.scoped.resolvedMvnDeps,
        Seq("impl-1.0.jar", "api-1.0.jar"),
        absent = Seq("core-1.0.jar")
      )
      check(_.scoped.resolvedRunMvnDeps, Seq("impl-1.0.jar", "api-1.0.jar", "core-1.0.jar"))
    }

    // dependency management
    test("bomModuleDeps") - check(
      _.usesBomMod.compileClasspath,
      Seq("lib-c-2.0.jar"),
      absent = Seq("lib-c-1.0.jar")
    )
    test("depManagementExclusions") - check(
      _.dmExcl.compileClasspath,
      Seq("lib-a-1.0.jar", "lib-b-1.0.jar"),
      absent = Seq("lib-c-1.0.jar")
    )
    test("testJarType") - check(_.testJar.compileClasspath, Seq("testlib-1.0-tests.jar"))
    test("upstreamDepManagement") {
      // Documented difference: the depManagement of an upstream module applies to that
      // module's own dependency declarations only, as in a Maven reactor (`mvn` resolves
      // lib-c 1.0 here too); Coursier applies it to everything below that module.
      val (u1Coursier, u1Maven) =
        check(_.u1.compileClasspath, Seq("lib-a-1.0.jar", "lib-b-1.0.jar"))
      assert(u1Coursier.contains("lib-c-2.0.jar"))
      assert(u1Maven.contains("lib-c-1.0.jar"))
      // It never applies to the dependencies of the modules depending on it
      check(
        _.u2.compileClasspath,
        Seq("lib-b-1.0.jar", "lib-c-1.0.jar"),
        absent = Seq("lib-c-2.0.jar")
      )
    }

    // resolutionParams: forced versions apply to the whole graph, other parameters apply or fail
    test("forcedVersionsOfResolutionParams") - check(
      _.forcedParams.compileClasspath,
      Seq("lib-a-1.0.jar", "lib-b-1.0.jar", "lib-c-2.0.jar"),
      absent = Seq("lib-c-1.0.jar")
    )
    test("propertiesOfResolutionParams") {
      // Documented difference: Coursier interpolates dependency POMs with these
      // properties; Maven Resolver does not (`mvn -Dlib.version=2.0` fails the same way),
      // and the backend warns that it does not apply them
      assert(names(eval(CoursierBuild, _.properties.resolvedMvnDeps)).contains("lib-c-2.0.jar"))
      val failure = withIsolatedMaven {
        UnitTester(MavenBuild, null).scoped(t =>
          t(MavenBuild.properties.resolvedMvnDeps).left.toOption
        )
      }
      assert(failure.exists(_.toString.contains("org.example:lib-c:jar:${lib.version}")))
    }
    test("exclusionsOfResolutionParams") - check(
      _.exclusions.compileClasspath,
      Seq("lib-a-1.0.jar", "lib-b-1.0.jar"),
      absent = Seq("lib-c-1.0.jar")
    )
    test("unsupportedParametersFail") {
      def failure(task: Build => Task[?]) = withIsolatedMaven {
        UnitTester(MavenBuild, null).scoped(tester => tester(task(MavenBuild)).left.toOption)
      }
      val profiles = failure(_.profiles.resolvedMvnDeps)
      assert(profiles.exists(_.toString.contains("resolutionParams.profiles")))
      val customizer = failure(_.customized.resolvedMvnDeps)
      assert(customizer.exists(_.toString.contains("resolutionCustomizer")))
    }
    test("mapDependenciesOnTransitiveDependencies") {
      // Coursier maps transitive dependencies too; the Maven backend fails instead of
      // ignoring the mapping
      assert(names(eval(CoursierBuild, _.mapped.resolvedMvnDeps)).contains("lib-c-2.0.jar"))
      val failure = withIsolatedMaven {
        UnitTester(MavenBuild, null).scoped(t => t(MavenBuild.mapped.resolvedMvnDeps).left.toOption)
      }
      assert(failure.exists(_.toString.contains("org.example:lib-c:1.0 -> org.example:lib-c:2.0")))
    }

    test("coursierOnlyVersionSyntaxFails") {
      val failure = withIsolatedMaven {
        UnitTester(MavenBuild, null).scoped(t =>
          t(MavenBuild.coursierVersionSyntax.resolvedMvnDeps).left.toOption
        )
      }
      assert(failure.exists(
        _.toString.contains("not Coursier's `1.+` or `latest.*`: org.example:lib-c:1.+")
      ))
    }

    // showMvnDepsTree shows the resolution behind the classpath
    test("showMvnDepsTree") {
      def tree(args: MvnDepsTreeArgs) = withIsolatedMaven {
        UnitTester(MavenBuild, null).scoped(t => t(MavenBuild.conflict.showMvnDepsTree(args)))
      }
      val default = tree(MvnDepsTreeArgs()).toOption.get.value
      // lib-c under lib-b lost against the direct lib-c (nearest wins) and is not shown,
      // like in `mvn dependency:tree`; impl's runtime dependency core is not in the
      // compile scope
      val expected =
        """├─ scoped
          |│  └─ org.example:impl:1.0
          |│     └─ org.example:api:1.0
          |├─ org.example:lib-a:1.0
          |│  └─ org.example:lib-b:1.0 -> 2.0 (managed)
          |└─ org.example:lib-c:2.0""".stripMargin
      assert(default == expected)
      val runtime = tree(MvnDepsTreeArgs(withRuntime = mainargs.Flag(true))).toOption.get.value
      assert(runtime.contains("org.example:core:1.0"))
      assert(!default.contains("org.example:core:1.0"))
      val classpath = names(eval(MavenBuild, _.conflict.resolvedMvnDeps))
      assert(classpath.contains("lib-b-2.0.jar") && classpath.contains("lib-c-2.0.jar"))
      val inverse = tree(MvnDepsTreeArgs(inverse = mainargs.Flag(true)))
      assert(inverse.left.toOption.exists(_.toString.contains("not supported")))
    }

    // every repository is used, also when URLs share a long prefix
    test("repositoriesWithTheSameUrlPrefix") - check(
      _.twoRepos.resolvedMvnDeps,
      Seq("demo-1.0.jar")
    )

    // Tasks that resolve the module's own (synthetic) coordinates stay on Coursier and
    // work with the Maven backend; the BSP tasks use the Maven resolution.
    test("bspSourcesFromTheMavenResolution") {
      val viaMaven = eval(MavenBuild, _.pub.bspMvnDependencySources)
      assert(names(viaMaven) == Seq("lib-a-1.0-sources.jar"))
      assert(viaMaven.head.path.segments.toSeq.containsSlice(Seq(
        "local",
        "org",
        "example",
        "lib-a",
        "1.0"
      )))
      val viaCoursier = eval(CoursierBuild, _.pub.bspMvnDependencySources)
      assert(names(viaCoursier) == names(viaMaven))
    }
    test("bspDependencyModulesFromTheMavenResolution") {
      def modules(build: Build) =
        eval(build, _.pub.bspExt().bspBuildTargetDependencyModules).mvnDeps.toSet
      val expected = Set(
        ("org.example", "org.example:lib-a", "1.0"),
        ("org.example", "org.example:lib-b", "1.0"),
        ("org.example", "org.example:lib-c", "1.0")
      )
      assert(modules(MavenBuild) == expected)
      // Coursier's resolution also lists the module itself
      assert(modules(CoursierBuild).filter(_._1 != "mill-internal") == expected)
    }
    test("ivyStaysOnCoursier") {
      val viaMaven = os.read(eval(MavenBuild, _.pub.ivy).path)
      val viaCoursier = os.read(eval(CoursierBuild, _.pub.ivy).path)
      assert(viaMaven.contains("""name="lib-a" rev="1.0""""))
      assert(viaMaven == viaCoursier)
    }
    // No secret of settings.xml, of its ${env.X} variables or of the build reaches out/,
    // nor a SHA-256 digest of one
    test("noSecretsUnderOut") {
      val settings =
        """<settings>
          |  <servers>
          |    <server><id>corp</id><username>ci</username><password>${env.MILL_TEST_REPO_PASS}</password></server>
          |    <server><id>other</id><username>u</username><password>ServerSecret1</password></server>
          |  </servers>
          |  <proxies><proxy><id>p</id><active>false</active><protocol>http</protocol>
          |    <host>proxy.invalid</host><port>3128</port><username>pu</username>
          |    <password>ProxySecret1</password></proxy></proxies>
          |</settings>""".stripMargin
      val plain = Seq("EnvSecret1", "ServerSecret1", "ProxySecret1", "BuildSecret1")
      def sha256(s: String) = java.security.MessageDigest.getInstance("SHA-256")
        .digest(s.getBytes("UTF-8")).map("%02x".format(_)).mkString
      val secrets = plain ++ (plain :+ "MILL_TEST_REPO_PASS=EnvSecret1").map(sha256)
      withIsolatedMaven(settings) {
        val env = mill.api.Evaluator.defaultEnv ++ Map("MILL_TEST_REPO_PASS" -> "EnvSecret1")
        UnitTester(MavenBuild, null, env = env).scoped { tester =>
          val cp = tester(MavenBuild.withCredentials.resolvedMvnDeps)
          assert(cp.isRight)
          val inputs = tester(MavenResolverWorkerModule.sessionInputs).toOption.get.value
          assert(!secrets.exists(inputs.toString.contains))
          val leaks = os.walk(tester.outPath).filter(os.isFile).filter { f =>
            val content = new String(os.read.bytes(f), "ISO-8859-1")
            secrets.exists(content.contains)
          }
          assert(leaks.isEmpty)
        }
      }
    }

    // On the Coursier backend no task of the Maven backend is evaluated (the shared
    // worker module would leave its task outputs under out/)
    test("coursierBackendEvaluatesNoMavenTask") {
      def workerModuleOut(build: Build, tasks: Seq[Build => Task[?]]): Boolean =
        withIsolatedMaven {
          UnitTester(build, null).scoped { tester =>
            for (task <- tasks) assert(tester(task(build)).isRight)
            os.exists(tester.outPath / "mill.javalib.MavenResolverWorkerModule")
          }
        }
      val tasks = Seq[Build => Task[?]](
        _.b.test.compileClasspath,
        _.b.test.runClasspath,
        _.pub.bspMvnDependencySources,
        _.pub.bspExt().bspBuildTargetDependencyModules,
        _.pub.resolvedMvnSources,
        _.pub.ivy
      )
      assert(!workerModuleOut(CoursierBuild, tasks))
      assert(workerModuleOut(MavenBuild, tasks))
    }
    test("pomStaysOnCoursier") {
      val viaMaven = os.read(eval(MavenBuild, _.pub.pom).path)
      assert(viaMaven == os.read(eval(CoursierBuild, _.pub.pom).path))
    }
  }
}
