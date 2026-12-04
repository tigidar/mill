package mill.javalib

import utest.*

/** Where the Maven resolver backend finds settings.xml and the local repository. */
object MavenResolverSupportTests extends TestSuite {
  def config(
      props: Map[String, String] = Map.empty,
      env: Map[String, String] = Map.empty,
      home: os.Path = os.temp.dir(),
      workspace: os.Path = os.temp.dir()
  ) = MavenResolverWorkerModule.sessionConfig(props, env, home, workspace, offline = false)

  def tests: Tests = Tests {
    test("usesUserSettingsFromHomeWhenPresent") {
      val home = os.temp.dir()
      assert(config(home = home).userSettingsPath.isEmpty)
      os.write(home / ".m2" / "settings.xml", "<settings/>", createFolders = true)
      val c = config(home = home)
      assert(c.userSettingsPath == Some((home / ".m2" / "settings.xml").toString))
      assert(c.globalSettingsPath.isEmpty)
      // empty: the worker takes <localRepository> from settings.xml or ~/.m2/repository
      assert(c.localRepositoryPath == "")
    }
    test("honoursMavenPropertiesAndMavenHomeOfTheCommand") {
      val mavenHome = os.temp.dir()
      os.write(mavenHome / "conf" / "settings.xml", "<settings/>", createFolders = true)
      val userSettings = os.temp(contents = "<settings/>")
      val localRepo = os.temp.dir() / "m2"
      val c = config(
        props = Map(
          "maven.user.settings" -> userSettings.toString,
          "maven.repo.local" -> localRepo.toString
        ),
        env = Map("MAVEN_HOME" -> mavenHome.toString)
      )
      assert(c.userSettingsPath == Some(userSettings.toString))
      assert(c.globalSettingsPath == Some((mavenHome / "conf" / "settings.xml").toString))
      assert(c.localRepositoryPath == localRepo.toString)
    }
    test("relativePathsAreRelativeToTheWorkspace") {
      val workspace = os.temp.dir()
      os.write(workspace / "ci" / "settings.xml", "<settings/>", createFolders = true)
      val c = config(
        props = Map("maven.user.settings" -> "ci/settings.xml", "maven.repo.local" -> "out/m2"),
        workspace = workspace
      )
      assert(c.userSettingsPath == Some((workspace / "ci" / "settings.xml").toString))
      assert(c.localRepositoryPath == (workspace / "out" / "m2").toString)
    }
    test("missingExplicitSettingsFileIsAnError") {
      val missing = os.temp.dir() / "no-such.xml"
      for (property <- Seq("maven.user.settings", "maven.installation.settings")) {
        val e = scala.util.Try(config(props = Map(property -> missing.toString))).failed.get
        assert(e.isInstanceOf[IllegalArgumentException])
        assert(e.getMessage.contains(s"settings file does not exist: $missing"))
      }
    }
    test("passesTheReferencedEnvironmentVariables") {
      val settings = os.temp(contents =
        "<settings><localRepository>${env.REPO_DIR}</localRepository></settings>"
      )
      val c = config(
        props = Map("maven.user.settings" -> settings.toString),
        env = Map("REPO_DIR" -> "/repo", "UNRELATED" -> "x")
      )
      assert(c.environment == Map("REPO_DIR" -> "/repo"))
    }
  }
}
