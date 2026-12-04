package mill.scalalib

import mill.*
import mill.api.{Discover, ResolverType}
import mill.testkit.{TestRootModule, UnitTester}
import utest.*

/**
 * `ScalaModule` aligns `scala-library`/`scala-reflect`/`scala-compiler` with `scalaVersion`
 * through forced versions in `resolutionParams`; the Maven resolver backend must apply
 * them to the whole graph like Coursier does. Both backends resolve from a Maven
 * repository in a local directory (no network, no `~/.m2`).
 */
object MavenResolverScalaTests extends TestSuite {

  private def sha1(bytes: Array[Byte]) =
    java.security.MessageDigest.getInstance("SHA-1").digest(bytes).map("%02x".format(_)).mkString

  /** scala-logging 3.9.5 depends on scala-reflect 2.13.8, like the real artifact. */
  val repoDir: os.Path = {
    val root = os.temp.dir(prefix = "maven-scala-repo")
    def write(coords: String, deps: String*): Unit = {
      val Array(g, a, v) = coords.split(":")
      val dir = root / os.SubPath(g.replace('.', '/')) / a / v
      val depsXml = deps.map { d =>
        val Array(dg, da, dv) = d.split(":")
        s"<dependency><groupId>$dg</groupId><artifactId>$da</artifactId><version>$dv</version></dependency>"
      }.mkString
      val pom =
        s"""<project><modelVersion>4.0.0</modelVersion><groupId>$g</groupId>
           |<artifactId>$a</artifactId><version>$v</version>
           |<dependencies>$depsXml</dependencies></project>""".stripMargin.getBytes("UTF-8")
      // an empty zip file
      val jar = Array[Byte](80, 75, 5, 6) ++ Array.fill[Byte](18)(0)
      for ((name, bytes) <- Seq(s"$a-$v.pom" -> pom, s"$a-$v.jar" -> jar)) {
        os.write(dir / name, bytes, createFolders = true)
        os.write(dir / s"$name.sha1", sha1(bytes))
      }
    }
    write("org.scala-lang:scala-library:2.13.6")
    write("org.scala-lang:scala-library:2.13.8")
    write("org.scala-lang:scala-reflect:2.13.6", "org.scala-lang:scala-library:2.13.6")
    write("org.scala-lang:scala-reflect:2.13.8", "org.scala-lang:scala-library:2.13.8")
    write(
      "com.typesafe.scala-logging:scala-logging_2.13:3.9.5",
      "org.scala-lang:scala-library:2.13.8",
      "org.scala-lang:scala-reflect:2.13.8"
    )
    root
  }

  abstract class Build(backend: ResolverType) extends TestRootModule {
    object s extends ScalaModule {
      override private[mill] def resolverBackend = backend
      override def repositoriesTask =
        Task.Anon(Seq(coursier.maven.MavenRepository(repoDir.toNIO.toUri.toString)))
      def scalaVersion = "2.13.6"
      def mvnDeps = Seq(mvn"com.typesafe.scala-logging::scala-logging:3.9.5")
    }
  }
  object CoursierBuild extends Build(ResolverType.Coursier) {
    lazy val millDiscover = Discover[this.type]
  }
  object MavenBuild extends Build(ResolverType.Maven) {
    lazy val millDiscover = Discover[this.type]
  }

  def resolved(build: Build): Seq[String] = {
    val dir = os.temp.dir(prefix = "maven-scala-test")
    os.write(dir / "settings.xml", "<settings/>")
    val props = Seq(
      "maven.repo.local" -> (dir / "local").toString,
      "maven.user.settings" -> (dir / "settings.xml").toString
    )
    val previous = props.map { case (k, _) => k -> sys.props.get(k) }
    props.foreach { case (k, v) => sys.props(k) = v }
    try
      UnitTester(build, null).scoped { tester =>
        tester(build.s.resolvedMvnDeps).toOption.get.value.map(_.path.last)
      }
    finally {
      previous.foreach {
        case (k, Some(v)) => sys.props(k) = v
        case (k, None) => sys.props.remove(k)
      }
      os.remove.all(dir)
    }
  }

  def tests: Tests = Tests {
    test("scalaArtifactsAlignedWithScalaVersion") {
      val expected = Set(
        "scala-library-2.13.6.jar",
        "scala-reflect-2.13.6.jar",
        "scala-logging_2.13-3.9.5.jar"
      )
      assert(resolved(CoursierBuild).toSet == expected)
      assert(resolved(MavenBuild).toSet == expected)
    }
  }
}
