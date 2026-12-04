package mill.integration

import mill.testkit.UtestIntegrationTestSuite
import utest.*

/**
 * The Maven resolver backend end to end. The build resolves gson from Maven Central (like
 * most integration tests); `.mill-jvm-opts` points the backend at a local repository in
 * the workspace and an empty settings.xml, so `~/.m2` is never used.
 */
object MavenResolverTests extends UtestIntegrationTestSuite {
  def enableMavenBackend(tester: mill.testkit.IntegrationTester): Unit =
    tester.modifyFile(
      tester.workspacePath / "build.mill",
      content => s"//| mill-resolver-backend: maven\n$content"
    )

  val tests: Tests = Tests {

    test("coursierBackendUnchanged") - integrationTest { tester =>
      import tester.*
      val cp = eval(("show", "foo.compileClasspath"))
      assert(cp.isSuccess)
      assert(upickle.read[Seq[String]](cp.out).exists(_.contains("gson-2.11.0.jar")))
      val run = eval("foo.run")
      assert(run.isSuccess)
      assert(run.out.contains("""["hello","maven-resolver"]"""))
      // Without the key, no task of the Maven backend runs and the module has no
      // Maven-specific task
      assert(!os.exists(workspacePath / "out" / "mill.javalib.MavenResolverWorkerModule"))
      assert(!os.exists(workspacePath / "maven-local-repo"))
      val tasks = eval(("resolve", "foo._"))
      assert(tasks.isSuccess)
      assert(!tasks.out.contains("mavenResolver"))
    }

    test("mavenBackendEndToEnd") - integrationTest { tester =>
      import tester.*
      enableMavenBackend(tester)
      val cp = eval(("show", "foo.compileClasspath"))
      assert(cp.isSuccess)
      val gson = upickle.read[Seq[String]](cp.out).filter(_.contains("gson-2.11.0.jar"))
      assert(gson.size == 1)
      // from the Maven local repository configured in .mill-jvm-opts (relative to the
      // workspace), not from the Coursier cache
      val gsonPath =
        os.Path(gson.head.split("::").last.replace("$WORKSPACE", workspacePath.toString))
      assert(gsonPath.startsWith(
        workspacePath / "maven-local-repo" / os.SubPath("com/google/code/gson/gson/2.11.0")
      ))

      val run = eval("foo.run")
      assert(run.isSuccess)
      assert(run.out.contains("""["hello","maven-resolver"]"""))
    }

    test("settingsEnvValuesStayOutOfOut") - integrationTest { tester =>
      import tester.*
      enableMavenBackend(tester)
      // a settings.xml inside the workspace (read by a Task.Input only) with an ${env.X}
      // password, as CI settings files have
      os.write.over(
        workspacePath / ".mill-jvm-opts",
        "-Dmaven.repo.local=maven-local-repo\n-Dmaven.user.settings=env-settings.xml\n"
      )
      val env = Map("MILL_IT_REPO_PASS" -> "ItSecret4711")
      val cp = eval(("show", "foo.compileClasspath"), env = env)
      assert(cp.isSuccess)
      val inputs = eval(("show", "mill.javalib.MavenResolverWorkerModule/sessionInputs"), env = env)
      assert(inputs.isSuccess)
      assert(inputs.out.contains("MILL_IT_REPO_PASS"))
      assert(!inputs.out.contains("ItSecret4711"))
      val leaks = os.walk(workspacePath / "out").filter(os.isFile)
        .filter(f => new String(os.read.bytes(f), "ISO-8859-1").contains("ItSecret4711"))
      assert(leaks.isEmpty)
    }

    test("idePublishAndTreeWithMavenBackend") - integrationTest { tester =>
      import tester.*
      enableMavenBackend(tester)
      // BSP sources come from the Maven resolution
      val sources = eval(("show", "foo.bspMvnDependencySources"))
      assert(sources.isSuccess)
      val sourceJars = upickle.read[Seq[String]](sources.out)
      assert(sourceJars.exists(p => p.contains("maven-local-repo") && p.endsWith("-sources.jar")))
      // publishing metadata resolves the module itself with Coursier, also with the key
      val ivy = eval(("show", "foo.ivy"))
      assert(ivy.isSuccess)
      val tree = eval("foo.showMvnDepsTree")
      assert(tree.isSuccess)
      assert(tree.out.contains("com.google.code.gson:gson:2.11.0"))
    }

    test("invalidBackendValue") - integrationTest { tester =>
      import tester.*
      // Add an invalid resolver backend header — this is caught by the launcher
      // before any daemon interaction, producing a clear error.
      modifyFile(
        workspacePath / "build.mill",
        content => s"//| mill-resolver-backend: invalid\n$content"
      )

      val result = eval("foo.compile")
      assert(!result.isSuccess)
      // one clear line, no stack trace, no "Mill launcher failed"
      assert(result.err.linesIterator.exists(
        _ == "mill-resolver-backend: Unknown resolver backend 'invalid'. Valid values: coursier, maven"
      ))
      assert(!result.err.contains("\tat "))
      assert(!result.err.contains("Exception"))
      assert(!result.err.contains("Mill launcher failed"))
    }
  }
}
