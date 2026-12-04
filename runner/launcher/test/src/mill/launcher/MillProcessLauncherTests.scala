package mill.launcher

import mill.api.ResolverType
import utest.*

object MillProcessLauncherTests extends TestSuite {
  val tests: Tests = Tests {
    test("resolverBackend") {
      test("defaultsToCoursierWhenNoConfig") {
        val workDir = os.temp.dir()
        val result = MillProcessLauncher.resolverBackend(workDir)
        assert(result == ResolverType.Coursier)
      }
      test("readsMavenFromDotFile") {
        val workDir = os.temp.dir()
        os.write(workDir / ".mill-resolver-backend", "maven")
        val result = MillProcessLauncher.resolverBackend(workDir)
        assert(result == ResolverType.Maven)
      }
      test("readsCoursierFromDotFile") {
        val workDir = os.temp.dir()
        os.write(workDir / ".mill-resolver-backend", "coursier")
        val result = MillProcessLauncher.resolverBackend(workDir)
        assert(result == ResolverType.Coursier)
      }
      test("caseInsensitive") {
        val workDir = os.temp.dir()
        os.write(workDir / ".mill-resolver-backend", "Maven")
        val result = MillProcessLauncher.resolverBackend(workDir)
        assert(result == ResolverType.Maven)
      }
      test("invalidValueFailsFast") {
        val workDir = os.temp.dir()
        os.write(workDir / ".mill-resolver-backend", "nix")
        val result = scala.util.Try(MillProcessLauncher.resolverBackend(workDir))
        assert(result.isFailure)
        // a MillException, so that the launcher prints the message without a stack trace
        val ex = result.failed.get.asInstanceOf[mill.api.daemon.MillException]
        assert(
          ex.getMessage == "mill-resolver-backend: Unknown resolver backend 'nix'. Valid values: coursier, maven"
        )
      }
      test("readsMavenFromBuildHeader") {
        val workDir = os.temp.dir()
        os.write(
          workDir / "build.mill",
          """//| mill-resolver-backend: maven
            |package build
            |""".stripMargin
        )
        val result = MillProcessLauncher.resolverBackend(workDir)
        assert(result == ResolverType.Maven)
      }
      test("dotFileOverridesBuildHeader") {
        val workDir = os.temp.dir()
        os.write(
          workDir / "build.mill",
          """//| mill-resolver-backend: maven
            |package build
            |""".stripMargin
        )
        os.write(workDir / ".mill-resolver-backend", "coursier")
        val result = MillProcessLauncher.resolverBackend(workDir)
        assert(result == ResolverType.Coursier)
      }
    }
    test("loadMillConfig") {
      test("resolverBackendKeyReturnsValueFromDotFile") {
        val workDir = os.temp.dir()
        os.write(workDir / ".mill-resolver-backend", "maven")
        val result =
          MillProcessLauncher.loadMillConfig(
            mill.constants.ConfigConstants.millResolverBackend,
            workDir
          )
        assert(result == Seq("maven"))
      }
      test("resolverBackendKeyReturnsEmptyWhenNoFile") {
        val workDir = os.temp.dir()
        val result =
          MillProcessLauncher.loadMillConfig(
            mill.constants.ConfigConstants.millResolverBackend,
            workDir
          )
        assert(result.isEmpty)
      }
    }
    test("millLaunchJvmCommand") {
      test("passesBackendToDaemonAndKeepsConfiguredJvm") {
        // The backend is forwarded to the daemon; it must not change how the daemon JVM
        // is chosen (`mill-jvm-version` used to be silently replaced by JAVA_HOME).
        val workDir = os.temp.dir()
        os.write(workDir / ".mill-resolver-backend", "maven")
        os.write(workDir / ".mill-jvm-version", "system")
        val cmd = MillProcessLauncher.millLaunchJvmCommand(Seq.empty, Map.empty, workDir, Seq.empty)
        assert(cmd.head == "java")
        assert(cmd.contains("-Dmill.resolver.backend=maven"))
      }
    }
    test("defaultBackendAddsNothing") {
      // A build without the key (or with the default value) starts the daemon exactly as
      // before the Maven backend existed
      val workDir = os.temp.dir()
      os.write(workDir / ".mill-jvm-version", "system")
      val withoutKey =
        MillProcessLauncher.millLaunchJvmCommand(Seq.empty, Map.empty, workDir, Seq.empty)
      val optsWithoutKey = MillProcessLauncher.computeJvmOpts(workDir, Map.empty)
      assert(!withoutKey.exists(_.contains("mill.resolver.backend")))
      assert(!optsWithoutKey.exists(_.contains("mill.resolver.backend")))
      os.write(workDir / ".mill-resolver-backend", "coursier")
      assert(
        MillProcessLauncher.millLaunchJvmCommand(Seq.empty, Map.empty, workDir, Seq.empty) ==
          withoutKey
      )
      assert(MillProcessLauncher.computeJvmOpts(workDir, Map.empty) == optsWithoutKey)
    }
    test("computeJvmOpts") {
      test("changesWithBackendSoTheDaemonRestarts") {
        val workDir = os.temp.dir()
        val viaCoursier = MillProcessLauncher.computeJvmOpts(workDir, Map.empty)
        os.write(workDir / ".mill-resolver-backend", "maven")
        val viaMaven = MillProcessLauncher.computeJvmOpts(workDir, Map.empty)
        assert(viaCoursier != viaMaven)
      }
    }
  }
}
