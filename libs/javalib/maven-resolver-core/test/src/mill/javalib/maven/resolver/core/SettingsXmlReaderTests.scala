package mill.javalib.maven.resolver.core

import utest.*

import scala.jdk.CollectionConverters.*

object SettingsXmlReaderTests extends TestSuite {

  private def withTempDir[A](f: os.Path => A): A = {
    val dir = os.temp.dir(prefix = "settings-xml-test")
    try f(dir)
    finally os.remove.all(dir)
  }

  /** The repositories of the active profiles of a settings file. */
  private def profileRepositories(path: String) =
    SettingsXmlReader.profileRepositories(
      SettingsXmlReader.loadRawSettings(userSettingsPath = Some(path))
    )

  private def writeSettingsXml(dir: os.Path, content: String): String = {
    val path = dir / "settings.xml"
    os.write(path, content)
    path.toString
  }

  val tests: Tests = Tests {

    test("parseEncryptedPasswordWithSettingsSecurity") {
      withTempDir { dir =>
        import org.codehaus.plexus.components.secdispatcher.internal.cipher.AESGCMNoPadding
        import org.codehaus.plexus.components.secdispatcher.internal.dispatchers.MasterDispatcher
        import org.codehaus.plexus.components.secdispatcher.internal.{DefaultSecDispatcher, SecUtil}
        import org.codehaus.plexus.components.secdispatcher.model.{
          Config,
          ConfigProperty,
          SettingsSecurity
        }

        val cipher = AESGCMNoPadding()
        val masterPassword = "testMasterPassword"
        val plainPassword = "mySecretPassword"

        // Create a MasterSource that returns our known master password
        val testSource = new org.codehaus.plexus.components.secdispatcher.MasterSource {
          override def handle(config: String): String = masterPassword
          override def validateConfiguration(config: String) = null
        }

        val masterDispatcher = MasterDispatcher(
          java.util.Map.of("AES/GCM/NoPadding", cipher),
          java.util.Map.of("test", testSource)
        )

        // Write settings-security4.xml using the model API for correct format
        val secConfigPath = (dir / "settings-security4.xml").toNIO
        val secModel = SettingsSecurity()
        secModel.setDefaultDispatcher("master")
        val masterConf = Config()
        masterConf.setName("master")
        val srcProp = ConfigProperty()
        srcProp.setName("source")
        srcProp.setValue("test:ignored")
        masterConf.addProperty(srcProp)
        val cipherProp = ConfigProperty()
        cipherProp.setName("cipher")
        cipherProp.setValue("AES/GCM/NoPadding")
        masterConf.addProperty(cipherProp)
        secModel.addConfiguration(masterConf)
        SecUtil.write(secConfigPath, secModel, false)

        // Create SecDispatcher and encrypt a test password
        val dispatcher = DefaultSecDispatcher(
          java.util.Map.of[String, org.codehaus.plexus.components.secdispatcher.Dispatcher](
            "master",
            masterDispatcher
          ),
          secConfigPath
        )
        val encryptedStr = dispatcher.encrypt(
          plainPassword,
          java.util.Map.of("name", "master", "cipher", "AES/GCM/NoPadding")
        )

        // Write settings.xml with the encrypted password
        val settingsPath = writeSettingsXml(
          dir,
          s"""<settings xmlns="http://maven.apache.org/SETTINGS/1.2.0">
             |  <servers>
             |    <server>
             |      <id>encrypted-repo</id>
             |      <username>admin</username>
             |      <password>$encryptedStr</password>
             |    </server>
             |  </servers>
             |</settings>""".stripMargin
        )

        // Decrypt using the same dispatcher via the private[core] overload
        val settings =
          SettingsXmlReader.loadRawSettings(userSettingsPath = Some(settingsPath))
        SettingsXmlReader.decryptPasswords(settings, dispatcher)
        val server = settings.getServers.asScala.find(_.getId == "encrypted-repo").get
        assert(server.getUsername == "admin")
        assert(server.getPassword == plainPassword)
      }
    }

    test("parseActiveProfileRepository") {
      withTempDir { dir =>
        val settingsPath = writeSettingsXml(
          dir,
          """<settings xmlns="http://maven.apache.org/SETTINGS/1.2.0">
            |  <profiles>
            |    <profile>
            |      <id>enterprise</id>
            |      <repositories>
            |        <repository>
            |          <id>enterprise-releases</id>
            |          <url>https://nexus.example.com/releases</url>
            |        </repository>
            |      </repositories>
            |    </profile>
            |  </profiles>
            |  <activeProfiles>
            |    <activeProfile>enterprise</activeProfile>
            |  </activeProfiles>
            |</settings>""".stripMargin
        )

        val repos = profileRepositories(settingsPath)
        assert(repos.size == 1)
        val repo = repos.head
        assert(repo.getId == "enterprise-releases")
        assert(repo.getUrl == "https://nexus.example.com/releases")
        assert(repo.getLayout == "default")
      }
    }

    test("envInterpolationUsesTheGivenEnvironment") {
      // The Mill daemon's own environment can be older than the command's
      withTempDir { dir =>
        val settingsPath = writeSettingsXml(
          dir,
          """<settings><localRepository>${env.MILL_TEST_REPO_DIR}</localRepository></settings>"""
        )
        val settings = SettingsXmlReader.loadRawSettings(
          userSettingsPath = Some(settingsPath),
          environment = Map("MILL_TEST_REPO_DIR" -> "/from/the/command")
        )
        assert(settings.getLocalRepository == "/from/the/command")
      }
    }

    test("inactiveProfileRepositoryIgnored") {
      withTempDir { dir =>
        val settingsPath = writeSettingsXml(
          dir,
          """<settings xmlns="http://maven.apache.org/SETTINGS/1.2.0">
            |  <profiles>
            |    <profile>
            |      <id>unused-profile</id>
            |      <repositories>
            |        <repository>
            |          <id>unused-repo</id>
            |          <url>https://unused.example.com/</url>
            |        </repository>
            |      </repositories>
            |    </profile>
            |  </profiles>
            |</settings>""".stripMargin
        )

        assert(profileRepositories(settingsPath).isEmpty)
      }
    }
  }
}
