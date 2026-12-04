package mill.javalib

import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import java.util.zip.{ZipEntry, ZipOutputStream}

/**
 * Writes a Maven-layout repository (POMs, jars, SHA-1 checksums) into a directory, so that
 * the Maven resolver backend tests resolve from local files only (same as the worker
 * tests' `TestRepo`).
 */
private[javalib] object MavenTestRepo {

  /** A `<dependency>`; `coords` is `group:artifact:version`, the version may be empty. */
  case class Dep(
      coords: String,
      scope: String = "",
      optional: Boolean = false,
      exclusions: Seq[String] = Nil,
      tpe: String = "",
      classifier: String = ""
  )

  /**
   * An artifact with its POM. `classifiers` are extra jars (such as `sources` or `tests`);
   * `packaging = "pom"` writes no jar.
   */
  case class Module(
      coords: String,
      deps: Seq[Dep] = Nil,
      managed: Seq[Dep] = Nil,
      packaging: String = "jar",
      classifiers: Seq[String] = Nil,
      pomExtra: String = ""
  )

  def write(root: os.Path, modules: Module*): os.Path = {
    modules.foreach { m =>
      val Array(g, a, v) = m.coords.split(":")
      val dir = root / os.SubPath(g.replace('.', '/')) / a / v
      writeWithSha1(dir / s"$a-$v.pom", pom(m).getBytes("UTF-8"))
      if (m.packaging != "pom") writeWithSha1(dir / s"$a-$v.jar", jar(s"$a-$v"))
      m.classifiers.foreach(c => writeWithSha1(dir / s"$a-$v-$c.jar", jar(s"$a-$v-$c")))
    }
    root
  }

  def writeWithSha1(path: os.Path, bytes: Array[Byte]): Unit = {
    os.write.over(path, bytes, createFolders = true)
    os.write.over(os.Path(s"$path.sha1"), sha1(bytes))
  }

  def sha1(bytes: Array[Byte]): String =
    MessageDigest.getInstance("SHA-1").digest(bytes).map("%02x".format(_)).mkString

  private def jar(entry: String): Array[Byte] = {
    val out = ByteArrayOutputStream()
    val zip = ZipOutputStream(out)
    zip.putNextEntry(ZipEntry(s"$entry.txt"))
    zip.write(entry.getBytes("UTF-8"))
    zip.closeEntry()
    zip.close()
    out.toByteArray
  }

  private def depXml(d: Dep): String = {
    val parts = d.coords.split(":", -1)
    def elem(name: String, value: String) =
      if (value.isEmpty) "" else s"<$name>$value</$name>"
    val exclusions =
      if (d.exclusions.isEmpty) ""
      else d.exclusions.map { e =>
        val Array(eg, ea) = e.split(":")
        s"<exclusion><groupId>$eg</groupId><artifactId>$ea</artifactId></exclusion>"
      }.mkString("<exclusions>", "", "</exclusions>")
    s"<dependency>${elem("groupId", parts(0))}${elem("artifactId", parts(1))}" +
      s"${elem("version", parts.lift(2).getOrElse(""))}${elem("type", d.tpe)}" +
      s"${elem("classifier", d.classifier)}${elem("scope", d.scope)}" +
      s"${if (d.optional) "<optional>true</optional>" else ""}$exclusions</dependency>"
  }

  private def pom(m: Module): String = {
    val Array(g, a, v) = m.coords.split(":")
    val managed =
      if (m.managed.isEmpty) ""
      else m.managed.map(depXml).mkString(
        "<dependencyManagement><dependencies>",
        "",
        "</dependencies></dependencyManagement>"
      )
    s"""<project xmlns="http://maven.apache.org/POM/4.0.0"><modelVersion>4.0.0</modelVersion>
       |<groupId>$g</groupId><artifactId>$a</artifactId><version>$v</version>
       |<packaging>${m.packaging}</packaging>
       |$managed<dependencies>${m.deps.map(depXml).mkString}</dependencies>
       |${m.pomExtra}</project>
       |""".stripMargin
  }
}
