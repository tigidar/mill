package mill.javalib.maven.resolver.core

import utest.*

/**
 * The engine's own decisions: the local repository and the repository ids. How sessions
 * resolve is tested in the worker's tests, against local repositories.
 */
object MavenResolverEngineTests extends TestSuite {

  private def withTempDir[A](f: os.Path => A): A = {
    val dir = os.temp.dir(prefix = "maven-resolver-test")
    try f(dir)
    finally os.remove.all(dir)
  }

  val tests: Tests = Tests {

    test("localRepositoryFromSettingsXml") {
      withTempDir { dir =>
        os.write(
          dir / "settings.xml",
          s"<settings><localRepository>${dir / "from-settings"}</localRepository></settings>"
        )
        val engine = MavenResolverEngine(
          localRepositoryPath = "",
          userSettingsPath = Some((dir / "settings.xml").toString)
        )
        try {
          val base = engine.session.getLocalRepository.getBasePath
          assert(base == (dir / "from-settings").toNIO)
        } finally engine.close()
      }
    }

    test("repositoryIds") {
      withTempDir { dir =>
        os.write(
          dir / "settings.xml",
          """<settings><profiles><profile><id>p</id><repositories><repository>
            |<id>corp</id><url>https://repo.example.com/releases/</url>
            |</repository></repositories></profile></profiles>
            |<activeProfiles><activeProfile>p</activeProfile></activeProfiles></settings>""".stripMargin
        )
        val engine = MavenResolverEngine(
          localRepositoryPath = (dir / "local").toString,
          userSettingsPath = Some((dir / "settings.xml").toString)
        )
        try {
          assert(engine.repositoryId("https://repo1.maven.org/maven2/") == "central")
          assert(engine.repositoryId("https://repo.maven.apache.org/maven2") == "central")
          assert(engine.repositoryId("https://repo.example.com/releases") == "corp")
          assert(
            engine.repositoryId("https://other.example.com/") ==
              MavenResolverEngine.urlRepositoryId("https://other.example.com")
          )
        } finally engine.close()
      }
    }

    test("profileRepositoryUpdatePolicy") {
      // the repository's <updatePolicy> applies, as in `mvn`: the session sets none
      withTempDir { dir =>
        os.write(
          dir / "settings.xml",
          """<settings><profiles><profile><id>p</id><repositories><repository>
            |<id>corp</id><url>https://repo.example.com/</url>
            |<snapshots><updatePolicy>always</updatePolicy></snapshots>
            |</repository></repositories></profile></profiles>
            |<activeProfiles><activeProfile>p</activeProfile></activeProfiles></settings>""".stripMargin
        )
        val engine =
          MavenResolverEngine((dir / "local").toString, Some((dir / "settings.xml").toString))
        try {
          val repo = engine.resolutionRepositories(engine.profileRepositories).head
          assert(repo.getPolicy(true).getUpdatePolicy == "always")
          assert(repo.getPolicy(false).getUpdatePolicy == "daily")
          assert(engine.session.getUpdatePolicy == null)
        } finally engine.close()
      }
    }

    test("urlRepositoryIdsAreUniqueAndStable") {
      // The 40-character prefix of these URLs is the same; the ids must not be
      val releases = "https://nexus.example.com/repository/maven-releases"
      val snapshots = "https://nexus.example.com/repository/maven-snapshots"
      val id = MavenResolverEngine.urlRepositoryId(releases)
      assert(id != MavenResolverEngine.urlRepositoryId(snapshots))
      assert(id == MavenResolverEngine.urlRepositoryId(releases + "/"))
      assert(id == "nexus.example.com_repository_maven_relea-" + id.takeRight(8))
      assert(id.matches("[a-zA-Z0-9._-]+"))
      // characters lost by the readable part still give different ids
      assert(
        MavenResolverEngine.urlRepositoryId("https://a.example/x-y") !=
          MavenResolverEngine.urlRepositoryId("https://a.example/x_y")
      )
    }
  }
}
