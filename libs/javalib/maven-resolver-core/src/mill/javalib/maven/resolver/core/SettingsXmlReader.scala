package mill.javalib.maven.resolver.core

import org.apache.maven.settings.{Repository, Settings}
import org.apache.maven.settings.building.{
  DefaultSettingsBuilderFactory,
  DefaultSettingsBuildingRequest
}
import org.codehaus.plexus.components.secdispatcher.SecDispatcher
import org.codehaus.plexus.components.secdispatcher.internal.DefaultSecDispatcher
import org.codehaus.plexus.components.secdispatcher.internal.dispatchers.LegacyDispatcher

import java.io.File
import java.nio.file.Paths
import scala.jdk.CollectionConverters.*
import scala.util.Try

/**
 * Reads Maven settings.xml files, decrypts Maven 3 encrypted passwords (`{...}`, with the
 * master password of `settings-security.xml`) of servers and proxies, and finds the
 * repositories of the active profiles.
 */
object SettingsXmlReader {

  /**
   * Load and merge user/global settings.xml into effective settings.
   *
   * Returns the raw `Settings` object with passwords still potentially encrypted.
   */
  def loadRawSettings(
      userSettingsPath: Option[String] = None,
      globalSettingsPath: Option[String] = None,
      environment: Map[String, String] = Map.empty
  ): Settings = {
    val request = DefaultSettingsBuildingRequest()
    userSettingsPath.foreach(p => request.setUserSettingsFile(File(p)))
    globalSettingsPath.foreach(p => request.setGlobalSettingsFile(File(p)))
    // `${env.X}` is interpolated from `environment` (the environment of the Mill command;
    // the process environment would be the long-running daemon's). Like `mvn`, which
    // also puts the environment into the system properties as `env.X`.
    val properties = java.util.Properties()
    properties.putAll(System.getProperties)
    environment.foreach((k, v) => properties.setProperty(s"env.$k", v))
    request.setSystemProperties(properties)

    val builder = DefaultSettingsBuilderFactory().newInstance()
    builder.build(request).getEffectiveSettings
  }

  /**
   * Decrypt encrypted passwords in server entries.
   *
   * Supports the Maven 3 format (`{...}` via `settings-security.xml`).
   * Plain-text passwords pass through unchanged.
   *
   * Decryption failures are silently ignored — the original encrypted string
   * is preserved, and resolution will fail later with a clear auth error
   * rather than crashing here.
   */
  def decryptPasswords(settings: Settings): Settings =
    decryptPasswords(settings, createSecDispatcher())

  /**
   * Decrypt encrypted passwords in server entries using the given dispatcher.
   *
   * Visible to tests so they can supply a custom dispatcher with a known
   * master password, since `LegacyDispatcher.encrypt()` is blocked in 4.x.
   */
  private[core] def decryptPasswords(
      settings: Settings,
      dispatcher: SecDispatcher
  ): Settings = {
    settings.getServers.asScala.foreach { server =>
      Option(server.getPassword).foreach { pwd =>
        if (dispatcher.isLegacyEncryptedString(pwd) || dispatcher.isEncryptedString(pwd)) {
          Try(dispatcher.decrypt(pwd)).foreach(server.setPassword)
        }
      }
      Option(server.getPassphrase).foreach { phrase =>
        if (dispatcher.isLegacyEncryptedString(phrase) || dispatcher.isEncryptedString(phrase)) {
          Try(dispatcher.decrypt(phrase)).foreach(server.setPassphrase)
        }
      }
    }
    // Maven decrypts <proxy> passwords too
    settings.getProxies.asScala.foreach { proxy =>
      Option(proxy.getPassword).foreach { pwd =>
        if (dispatcher.isLegacyEncryptedString(pwd) || dispatcher.isEncryptedString(pwd)) {
          Try(dispatcher.decrypt(pwd)).foreach(proxy.setPassword)
        }
      }
    }
    settings
  }

  /**
   * The repositories of the active profiles, in the order `mvn` puts them before a
   * project's repositories: the profile declared last first.
   *
   * A profile is active if it is listed in `<activeProfiles>` or has
   * `<activation><activeByDefault>true</activeByDefault></activation>` (for settings.xml
   * profiles, `mvn` keeps the latter also when another profile is listed). Other activation
   * conditions (JDK, OS, property, file) are not evaluated.
   */
  def profileRepositories(settings: Settings): Seq[Repository] = {
    val listed = settings.getActiveProfiles.asScala.toSet
    settings.getProfiles.asScala.toSeq
      .filter(p => listed(p.getId) || Option(p.getActivation).exists(_.isActiveByDefault))
      .reverse
      .flatMap(_.getRepositories.asScala)
  }

  /**
   * Create a `SecDispatcher` for Maven 3 (legacy) encrypted passwords.
   *
   * The `LegacyDispatcher` reads `settings-security.xml` from
   * `System.getProperty("settings.security")` or `~/.m2/settings-security.xml`.
   */
  private[core] def createSecDispatcher(): SecDispatcher = {
    val dispatchers = Map[String, org.codehaus.plexus.components.secdispatcher.Dispatcher](
      LegacyDispatcher.NAME -> LegacyDispatcher()
    ).asJava
    // Configuration file path for Maven 4 settings-security4.xml
    val configPath = Paths.get(
      System.getProperty("user.home"),
      ".m2",
      "settings-security4.xml"
    )
    DefaultSecDispatcher(dispatchers, configPath)
  }
}
