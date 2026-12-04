package mill.javalib.maven.resolver.worker.impl

import com.sun.net.httpserver.{HttpExchange, HttpServer}
import mill.javalib.internal.MavenResolverSupport.*
import utest.*

import java.net.InetSocketAddress
import java.util.Base64
import java.util.concurrent.ConcurrentLinkedQueue
import scala.jdk.CollectionConverters.*

/**
 * settings.xml mirrors, `<server>` credentials and `<proxy>` entries must apply to the
 * repositories Mill passes in, checked against local HTTP endpoints that require
 * credentials and log what they receive.
 */
object MavenResolverSettingsTests extends TestSuite {

  /** A one-artifact Maven repository: org.example:demo:1.0 (jar + pom + sha1). */
  private def writeRepo(root: os.Path): Unit = {
    val dir = root / "org" / "example" / "demo" / "1.0"
    val pom =
      """<project xmlns="http://maven.apache.org/POM/4.0.0"><modelVersion>4.0.0</modelVersion>
        |<groupId>org.example</groupId><artifactId>demo</artifactId><version>1.0</version>
        |</project>""".stripMargin
    os.write(dir / "demo-1.0.pom", pom, createFolders = true)
    os.write(dir / "demo-1.0.jar", Array[Byte](80, 75, 5, 6) ++ Array.fill[Byte](18)(0))
    for (f <- Seq("demo-1.0.pom", "demo-1.0.jar")) {
      val sha1 = java.security.MessageDigest.getInstance("SHA-1").digest(os.read.bytes(dir / f))
      os.write(dir / s"$f.sha1", sha1.map("%02x".format(_)).mkString)
    }
  }

  private def basicUser(header: String): Option[String] =
    Option(header).filter(_.startsWith("Basic ")).map { h =>
      String(Base64.getDecoder.decode(h.drop(6)), "UTF-8")
    }

  /**
   * Serves `root` for paths below `prefix`; requests without `user:password` in
   * `authHeader` get `challengeStatus` + `challengeHeader`. Logs "authUser path".
   */
  private def withServer[A](
      root: os.Path,
      prefix: String,
      authHeader: String,
      challengeStatus: Int,
      challengeHeader: String
  )(f: (Int, ConcurrentLinkedQueue[String]) => A): A = {
    val log = ConcurrentLinkedQueue[String]()
    val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    server.createContext(
      "/",
      (ex: HttpExchange) => {
        val user = basicUser(ex.getRequestHeaders.getFirst(authHeader))
        val path = ex.getRequestURI.getPath
        log.add(s"${user.getOrElse("-")} ${ex.getRequestURI}")
        val file = root / os.RelPath(path.stripPrefix(prefix).stripPrefix("/"))
        if (!user.contains("alice:s3cret")) {
          ex.getResponseHeaders.add(challengeHeader, "Basic realm=\"test\"")
          ex.sendResponseHeaders(challengeStatus, -1)
        } else if (path.startsWith(prefix) && os.isFile(file)) {
          val bytes = os.read.bytes(file)
          ex.sendResponseHeaders(200, if (ex.getRequestMethod == "HEAD") -1 else bytes.length)
          if (ex.getRequestMethod != "HEAD") ex.getResponseBody.write(bytes)
        } else ex.sendResponseHeaders(404, -1)
        ex.close()
      }
    )
    server.start()
    try f(server.getAddress.getPort, log)
    finally server.stop(0)
  }

  private def resolveDemo(settings: String, repo: Repository): Seq[String] =
    MavenResolverWorkerImplTests.withWorker(settings) { worker =>
      worker.resolve(
        MavenResolverWorkerImplTests.request(
          Seq(MavenResolverWorkerImplTests.dep("org.example:demo:1.0")),
          Seq(repo)
        ),
        MavenResolverWorkerImplTests.NoLog
      ).map(_.path)
    }

  private val central = Repository("https://repo1.maven.org/maven2/")

  /** A worker log that records the warnings and the ticker messages. */
  private class RecordingLog extends Log {
    val warnings = ConcurrentLinkedQueue[String]()
    val tickers = ConcurrentLinkedQueue[String]()
    def debug(msg: String): Unit = ()
    def warn(msg: String): Unit = warnings.add(msg)
    def ticker(msg: String): Unit = tickers.add(msg)
  }

  private def resolve(repos: Seq[Repository], log: Log = MavenResolverWorkerImplTests.NoLog) =
    MavenResolverWorkerImplTests.withWorker() { worker =>
      worker.resolve(
        MavenResolverWorkerImplTests.request(
          Seq(MavenResolverWorkerImplTests.dep("org.example:demo:1.0")),
          repos
        ),
        log
      ).map(_.path)
    }

  val tests: Tests = Tests {
    test("activeProfileRepositories") {
      // The build only has an empty repository; demo is in the repository of the active
      // settings.xml profile, as in a corporate settings.xml
      val empty = os.temp.dir()
      val profileRepo = os.temp.dir()
      writeRepo(profileRepo)
      def settings(activation: String) =
        s"""<settings><profiles><profile><id>corp</id>$activation
           |  <repositories><repository><id>corp-repo</id><url>${profileRepo.toNIO.toUri}</url></repository></repositories>
           |</profile><profile><id>other</id></profile></profiles>%s</settings>""".stripMargin
      def resolveWith(settingsXml: String) = scala.util.Try(
        MavenResolverWorkerImplTests.withWorker(settingsXml) { worker =>
          worker.resolve(
            MavenResolverWorkerImplTests.request(
              Seq(MavenResolverWorkerImplTests.dep("org.example:demo:1.0")),
              Seq(Repository(empty.toNIO.toUri.toString))
            ),
            MavenResolverWorkerImplTests.NoLog
          ).map(_.path)
        }
      )
      val listed =
        settings("").format("<activeProfiles><activeProfile>corp</activeProfile></activeProfiles>")
      assert(resolveWith(listed).get.exists(_.endsWith("demo-1.0.jar")))
      val byDefault =
        settings("<activation><activeByDefault>true</activeByDefault></activation>").format("")
      assert(resolveWith(byDefault).get.exists(_.endsWith("demo-1.0.jar")))
      // activeByDefault stays on when another profile is listed: `mvn` turns it off for POM
      // profiles only, not for settings.xml profiles
      val other = settings("<activation><activeByDefault>true</activeByDefault></activation>")
        .format("<activeProfiles><activeProfile>other</activeProfile></activeProfiles>")
      assert(resolveWith(other).get.exists(_.endsWith("demo-1.0.jar")))
      assert(resolveWith(settings("").format("")).isFailure)
    }

    test("profileRepositoriesComeFirst") {
      // As in `mvn`: the repositories of the active profiles before the build's, the profile
      // declared last first (here b, listed, before a, activeByDefault); c is not active.
      // Each repository has its own demo-1.0.jar.
      def repoWith(content: String) = {
        val root = os.temp.dir()
        writeRepo(root)
        TestRepo.writeWithSha1(
          root / "org/example/demo/1.0/demo-1.0.jar",
          content.getBytes("UTF-8")
        )
        root.toNIO.toUri.toString
      }
      def profile(id: String, activation: String = "") =
        s"<profile><id>$id</id>$activation<repositories><repository><id>repo-$id</id>" +
          s"<url>${repoWith(id)}</url></repository></repositories></profile>"
      val settings = "<settings><profiles>" +
        profile("a", "<activation><activeByDefault>true</activeByDefault></activation>") +
        profile("b") + profile("c") +
        "</profiles><activeProfiles><activeProfile>b</activeProfile></activeProfiles></settings>"
      val content = MavenResolverWorkerImplTests.withWorker(settings) { worker =>
        val resolved = worker.resolve(
          MavenResolverWorkerImplTests.request(
            Seq(MavenResolverWorkerImplTests.dep("org.example:demo:1.0")),
            Seq(Repository(repoWith("build")))
          ),
          MavenResolverWorkerImplTests.NoLog
        )
        os.read(os.Path(resolved.head.path))
      }
      assert(content == "b")
    }

    test("profileRepositoryCentralReplacesMavenCentral") {
      // A profile repository with the id `central` (as corporate settings.xml files declare
      // it) replaces Maven Central, whose id is `central` too: demo is only in the former
      val corp = os.temp.dir()
      writeRepo(corp)
      val paths = resolveDemo(
        s"""<settings><profiles><profile><id>corp</id><repositories><repository>
           |  <id>central</id><url>${corp.toNIO.toUri}</url></repository></repositories>
           |</profile></profiles><activeProfiles><activeProfile>corp</activeProfile></activeProfiles>
           |</settings>""".stripMargin,
        central
      )
      assert(paths.exists(_.endsWith("demo-1.0.jar")))
    }

    test("mirrorOfAProfileRepository") {
      // mirrors and <server> credentials apply to the profile repositories too
      val repo = os.temp.dir()
      writeRepo(repo)
      withServer(repo, "/mirror", "Authorization", 401, "WWW-Authenticate") { (port, log) =>
        val settings =
          s"""<settings>
             |  <mirrors><mirror><id>corp-mirror</id><mirrorOf>corp-repo</mirrorOf>
             |    <url>http://127.0.0.1:$port/mirror</url></mirror></mirrors>
             |  <servers><server><id>corp-mirror</id><username>alice</username><password>s3cret</password></server></servers>
             |  <profiles><profile><id>corp</id><repositories><repository><id>corp-repo</id>
             |    <url>http://repo.example.invalid/maven2</url></repository></repositories></profile></profiles>
             |  <activeProfiles><activeProfile>corp</activeProfile></activeProfiles>
             |</settings>""".stripMargin
        val paths = MavenResolverWorkerImplTests.withWorker(settings) { worker =>
          worker.resolve(
            MavenResolverWorkerImplTests.request(
              Seq(MavenResolverWorkerImplTests.dep("org.example:demo:1.0")),
              Nil
            ),
            MavenResolverWorkerImplTests.NoLog
          ).map(_.path)
        }
        assert(paths.exists(_.endsWith("demo-1.0.jar")))
        assert(
          log.asScala.exists(_.startsWith("alice:s3cret /mirror/org/example/demo/1.0/demo-1.0.jar"))
        )
      }
    }

    test("checksumMismatchFails") {
      val repo = os.temp.dir()
      writeRepo(repo)
      os.write.over(repo / "org/example/demo/1.0/demo-1.0.jar.sha1", "0" * 40)
      val result = scala.util.Try(resolve(Seq(Repository(repo.toNIO.toUri.toString))))
      assert(result.failed.get.getMessage.contains("Checksum validation failed"))
    }

    test("sourcesFailOnChecksumMismatch") {
      // a missing source jar is skipped, a corrupt one is an error
      val repo = TestRepo.write(
        os.temp.dir(),
        TestRepo.Module("org.example:demo:1.0", classifiers = Seq("sources"))
      )
      os.write.over(repo / "org/example/demo/1.0/demo-1.0-sources.jar.sha1", "0" * 40)
      val result = scala.util.Try(MavenResolverWorkerImplTests.withWorker() { worker =>
        worker.resolve(
          MavenResolverWorkerImplTests.request(
            Seq(MavenResolverWorkerImplTests.dep("org.example:demo:1.0")),
            Seq(Repository(repo.toNIO.toUri.toString)),
            sources = true
          ),
          MavenResolverWorkerImplTests.NoLog
        )
      })
      assert(result.failed.get.getMessage.contains("Checksum validation failed"))
    }

    test("missingChecksumAccepted") {
      // like Coursier, and unlike Maven Resolver's own `fail` policy: a repository without
      // checksum files, such as one filled by `mvn install`, is usable
      val repo = os.temp.dir()
      writeRepo(repo)
      os.list(repo / "org/example/demo/1.0").filter(_.ext == "sha1").foreach(os.remove)
      assert(resolve(Seq(Repository(repo.toNIO.toUri.toString))).exists(_.endsWith("demo-1.0.jar")))
    }

    test("repositoriesOfDependencyPomsAreNotUsed") {
      // demo's POM declares a repository; only the build's repositories may be contacted
      val other = os.temp.dir()
      writeRepo(other)
      withServer(other, "/pom-repo", "Authorization", 401, "WWW-Authenticate") { (port, log) =>
        val repo = TestRepo.write(
          os.temp.dir(),
          TestRepo.Module(
            "org.example:demo:1.0",
            deps = Seq(TestRepo.Dep("org.example:only-there:1.0")),
            pomExtra =
              s"<repositories><repository><id>pom-repo</id><url>http://127.0.0.1:$port/pom-repo</url>" +
                "</repository></repositories>"
          )
        )
        val result = scala.util.Try(resolve(Seq(Repository(repo.toNIO.toUri.toString))))
        assert(result.failed.get.getMessage.contains("org.example:only-there:jar:1.0"))
        assert(log.isEmpty)
      }
    }

    test("credentialsFromTheBuild") {
      val repo = os.temp.dir()
      writeRepo(repo)
      withServer(repo, "/releases", "Authorization", 401, "WWW-Authenticate") { (port, log) =>
        val paths = resolve(Seq(Repository(
          s"http://127.0.0.1:$port/releases",
          Some(Credentials("alice", Some("s3cret"), Nil))
        )))
        assert(paths.exists(_.endsWith("demo-1.0.jar")))
        assert(log.asScala.exists(_.startsWith("alice:s3cret /releases/")))
      }
    }

    test("invalidPomIsReported") {
      val repo = os.temp.dir()
      writeRepo(repo)
      TestRepo.writeWithSha1(
        repo / "org/example/demo/1.0/demo-1.0.pom",
        "<project><not-closed>".getBytes("UTF-8")
      )
      val log = RecordingLog()
      resolve(Seq(Repository(repo.toNIO.toUri.toString)), log)
      assert(log.warnings.asScala.exists(w =>
        w.contains("The POM for org.example:demo") && w.contains("is invalid")
      ))
    }

    test("downloadMessagesNameTheRepositoryId") {
      // the ticker is written to the task's log file under out/, and a repository URL can
      // hold a token (`${env.X}`): the messages name the repository id instead
      val repo = os.temp.dir()
      writeRepo(repo)
      val log = RecordingLog()
      MavenResolverWorkerImplTests.withWorker(
        s"""<settings><profiles><profile><id>p</id><repositories><repository><id>corp</id>
           |<url>${repo.toNIO.toUri}</url></repository></repositories></profile></profiles>
           |<activeProfiles><activeProfile>p</activeProfile></activeProfiles></settings>""".stripMargin
      )(_.resolve(
        MavenResolverWorkerImplTests.request(
          Seq(MavenResolverWorkerImplTests.dep("org.example:demo:1.0")),
          Nil
        ),
        log
      ))
      val tickers = log.tickers.asScala.toSeq
      assert(tickers.contains("Downloading from corp: org/example/demo/1.0/demo-1.0.jar"))
      assert(!tickers.exists(_.contains(repo.toString)))
    }

    test("mirrorOfCentralWithServerCredentials") {
      val repo = os.temp.dir()
      writeRepo(repo)
      withServer(repo, "/mirror", "Authorization", 401, "WWW-Authenticate") { (port, log) =>
        val paths = resolveDemo(
          s"""<settings>
             |  <mirrors><mirror>
             |    <id>corp</id><mirrorOf>central</mirrorOf>
             |    <url>http://127.0.0.1:$port/mirror</url>
             |  </mirror></mirrors>
             |  <servers><server>
             |    <id>corp</id><username>alice</username><password>s3cret</password>
             |  </server></servers>
             |</settings>""".stripMargin,
          central
        )
        assert(paths.exists(_.endsWith("demo-1.0.jar")))
        assert(
          log.asScala.exists(_.startsWith("alice:s3cret /mirror/org/example/demo/1.0/demo-1.0.jar"))
        )
      }
    }

    test("serverCredentialsForSettingsProfileRepository") {
      val repo = os.temp.dir()
      writeRepo(repo)
      withServer(repo, "/releases", "Authorization", 401, "WWW-Authenticate") { (port, log) =>
        val url = s"http://127.0.0.1:$port/releases"
        // Mill only has the URL; settings.xml knows the repository as "corp-releases"
        val paths = resolveDemo(
          s"""<settings>
             |  <servers><server>
             |    <id>corp-releases</id><username>alice</username><password>s3cret</password>
             |  </server></servers>
             |  <profiles><profile><id>corp</id><repositories><repository>
             |    <id>corp-releases</id><url>$url</url>
             |  </repository></repositories></profile></profiles>
             |  <activeProfiles><activeProfile>corp</activeProfile></activeProfiles>
             |</settings>""".stripMargin,
          Repository(url)
        )
        assert(paths.exists(_.endsWith("demo-1.0.jar")))
        assert(log.asScala.exists(_.startsWith("alice:s3cret /releases/")))
      }
    }

    test("authenticatedProxy") {
      val repo = os.temp.dir()
      writeRepo(repo)
      withServer(repo, "/maven2", "Proxy-Authorization", 407, "Proxy-Authenticate") {
        (port, log) =>
          val paths = resolveDemo(
            s"""<settings>
               |  <proxies><proxy>
               |    <id>corp-proxy</id><active>true</active><protocol>http</protocol>
               |    <host>127.0.0.1</host><port>$port</port>
               |    <username>alice</username><password>s3cret</password>
               |  </proxy></proxies>
               |</settings>""".stripMargin,
            // not resolvable: only reachable through the proxy
            Repository("http://repo.example.invalid/maven2")
          )
          assert(paths.exists(_.endsWith("demo-1.0.jar")))
          assert(log.asScala.exists(
            _.startsWith("alice:s3cret http://repo.example.invalid/maven2/org/example/demo/")
          ))
      }
    }
  }
}
